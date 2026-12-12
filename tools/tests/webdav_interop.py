#!/usr/bin/env python3
"""Local WsgiDAV wire-contract exercise. No external URL is accepted.
This is protocol interoperability evidence, not execution of Android/Ktor code.
Install WsgiDAV==4.3.3 in an isolated Python environment; run with --run.
"""
import argparse
import hashlib
import io
import json
import re
import struct
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from contextlib import contextmanager
from pathlib import Path
from wsgiref.simple_server import make_server, WSGIRequestHandler

LATEST = "orbis_latest_v2.backup"
MARKER = re.compile(r"orbis_v1_[a-f0-9-]{36}\.complete\.json")


class QuietHandler(WSGIRequestHandler):
    def log_message(self, *args):
        pass


class Faults:
    def __init__(self, app):
        self.app = app
        self.options_status = None
        self.fail_after_put_suffix = None
        self.corrupt_put_suffix = None
        self.calls = []

    def __call__(self, env, start):
        method, path = env["REQUEST_METHOD"], env["PATH_INFO"]
        self.calls.append((method, path))
        # wsgiref exposes an unbounded socket stream; WsgiDAV expects a server-bounded body.
        # Production WSGI servers provide this. Our fixture adapter caps synthetic bodies at 1 MiB.
        length = int(env.get("CONTENT_LENGTH") or 0)
        if not 0 <= length <= 1024 * 1024:
            raise ValueError("synthetic body too large")
        env["wsgi.input"] = io.BytesIO(env["wsgi.input"].read(length))
        if method == "OPTIONS" and self.options_status:
            start(f"{self.options_status} Synthetic", [("Content-Length", "0")])
            return [b""]
        if method == "PUT" and self.corrupt_put_suffix and path.endswith(self.corrupt_put_suffix):
            content = env["wsgi.input"].read(int(env["CONTENT_LENGTH"]))
            env["wsgi.input"] = io.BytesIO(b"x" * len(content))
        if method == "PUT" and self.fail_after_put_suffix and path.endswith(self.fail_after_put_suffix):
            result = self.app(env, lambda *args, **kwargs: None)
            try:
                list(result)
            finally:
                if hasattr(result, "close"):
                    result.close()
            start("503 Synthetic lost success reply", [("Content-Length", "0")])
            return [b""]
        return self.app(env, start)


@contextmanager
def server():
    from wsgidav.wsgidav_app import WsgiDAVApp
    with tempfile.TemporaryDirectory(prefix="orbis-webdav-synthetic-") as directory:
        app = WsgiDAVApp({
            "provider_mapping": {"/": directory},
            "simple_dc": {"user_mapping": {"*": True}},
            "http_authenticator": {"domain_controller": None},
            "verbose": 0,
            "logging": {"enable": False},
            "dir_browser": {"enable": False},
        })
        faults = Faults(app)
        http = make_server("127.0.0.1", 0, faults, handler_class=QuietHandler)
        thread = threading.Thread(target=http.serve_forever, daemon=True)
        thread.start()
        try:
            yield Client(f"http://127.0.0.1:{http.server_port}"), faults, Path(directory)
        finally:
            http.shutdown()
            http.server_close()
            thread.join(timeout=5)
            if thread.is_alive():
                raise RuntimeError("local server did not stop")


class Client:
    def __init__(self, base):
        self.base = base

    def request(self, method, name="", data=None, headers=None):
        # All names are synthetic, app-generated basenames; server is this process's loopback listener.
        if "/" in name or ".." in name:
            raise ValueError("invalid object name")
        request = urllib.request.Request(self.base + "/" + name, data=data, method=method, headers=headers or {})
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, response.headers, response.read()
        except urllib.error.HTTPError as failure:
            return failure.code, failure.headers, failure.read()

    def capability(self):
        code, headers, _ = self.request("OPTIONS")
        if code in (405, 501):
            return False
        if code not in range(200, 300):
            raise RuntimeError(f"http_{code}")
        return headers.get("X-Orbis-Atomic-Replace") == "bundle-v2"

    def get(self, name):
        code, _, data = self.request("GET", name)
        if code != 200:
            raise RuntimeError(f"http_{code}")
        return data

    def create_and_verify(self, name, data):
        code, _, _ = self.request("PUT", name, data, {"If-None-Match": "*", "Content-Type": "application/octet-stream"})
        # Whether PUT succeeded or lost its response, GET once; never replay PUT.
        actual = self.get(name)
        if actual != data:
            raise RuntimeError(f"unconfirmed_{code}")

    def publish(self, body, now):
        point = dict(version=1, id=str(uuid.uuid4()), createdAt=now, bytes=len(body),
                     sha256=hashlib.sha256(body).hexdigest(), includesDatabase=True,
                     includesFiles=True, includesConnectionSecrets=False)
        name = "orbis_v1_" + point["id"]
        self.create_and_verify(name + ".payload", body)
        self.create_and_verify(name + ".complete.json", json.dumps(point, separators=(",", ":")).encode())
        return point

    def names(self):
        body = b'<?xml version="1.0"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>'
        code, _, payload = self.request("PROPFIND", data=body, headers={"Depth": "1", "Content-Type": "application/xml"})
        if code != 207:
            raise RuntimeError(f"http_{code}")
        return [element.text.rstrip("/").rsplit("/", 1)[-1] for element in ET.fromstring(payload).findall("{DAV:}response/{DAV:}href")]

    def catalog(self):
        names = self.names()
        points = [json.loads(self.get(name)) for name in names if MARKER.fullmatch(name)]
        if LATEST in names:
            data = self.get(LATEST)
            if data[:8] != b"ORBISB2\n":
                raise ValueError("invalid bundle")
            size = struct.unpack(">I", data[8:12])[0]
            points.append(json.loads(data[12:12 + size]))
        return sorted(points, key=lambda p: (-p["createdAt"], p["id"]))

    def restore(self, point):
        name = "orbis_v1_" + point["id"]
        assert json.loads(self.get(name + ".complete.json")) == point
        body = self.get(name + ".payload")
        assert len(body) == point["bytes"] and hashlib.sha256(body).hexdigest() == point["sha256"]
        return body


class Interop(unittest.TestCase):
    def test_ordinary_wsgidav_no_custom_header_backup_and_restore(self):
        with server() as (client, faults, _):
            self.assertFalse(client.capability())
            point = client.publish(b"synthetic archive only", 10)
            self.assertEqual([point], client.catalog())
            self.assertEqual(b"synthetic archive only", client.restore(point))
            self.assertNotIn("MOVE", [method for method, _ in faults.calls])

    def test_unsupported_options_405_and_501_still_publish(self):
        for status in (405, 501):
            with self.subTest(status=status), server() as (client, faults, _):
                faults.options_status = status
                self.assertFalse(client.capability())
                point = client.publish(b"synthetic version", 1)
                self.assertEqual([point], client.catalog())

    def test_denied_and_server_errors_do_not_downgrade_or_write(self):
        for status in (401, 403, 500, 503):
            with self.subTest(status=status), server() as (client, faults, _):
                faults.options_status = status
                with self.assertRaisesRegex(RuntimeError, f"http_{status}"):
                    client.capability()
                self.assertEqual(["OPTIONS"], [method for method, _ in faults.calls])

    def test_create_only_conflict_keeps_existing_bytes(self):
        with server() as (client, _, _):
            name = "orbis_v1_" + str(uuid.uuid4()) + ".payload"
            client.create_and_verify(name, b"first writer")
            code, _, _ = client.request("PUT", name, b"second writer", {"If-None-Match": "*"})
            self.assertEqual(412, code)
            self.assertEqual(b"first writer", client.get(name))

    def test_payload_and_marker_lost_success_reply_are_verified_without_replay(self):
        for suffix in (".payload", ".complete.json"):
            with self.subTest(suffix=suffix), server() as (client, faults, _):
                faults.fail_after_put_suffix = suffix
                point = client.publish(b"synthetic response lost after store", 2)
                self.assertEqual([point], client.catalog())
                self.assertEqual(2, sum(method == "PUT" for method, _ in faults.calls))

    def test_corrupt_payload_never_publishes_completion_marker(self):
        with server() as (client, faults, _):
            faults.corrupt_put_suffix = ".payload"
            with self.assertRaisesRegex(RuntimeError, "unconfirmed"):
                client.publish(b"original synthetic bytes", 1)
            self.assertEqual([], client.catalog())
            self.assertEqual(1, sum(method == "PUT" for method, _ in faults.calls))

    def test_old_fixed_bundle_cannot_hide_new_version(self):
        with server() as (client, _, root):
            old = dict(version=2, id=str(uuid.uuid4()), createdAt=1, bytes=3, sha256=hashlib.sha256(b"old").hexdigest())
            header = json.dumps(old).encode()
            (root / LATEST).write_bytes(b"ORBISB2\n" + struct.pack(">I", len(header)) + header + b"old")
            new = client.publish(b"new synthetic data", 2)
            self.assertEqual([new, old], client.catalog())
            self.assertEqual(2, len(client.catalog()))

    def test_parent_404_can_be_created_once_and_listed(self):
        with server() as (client, faults, _):
            code, _, _ = client.request("PROPFIND", "new-directory", headers={"Depth": "0"})
            self.assertEqual(404, code)
            self.assertEqual(201, client.request("MKCOL", "new-directory")[0])
            self.assertEqual(207, client.request("PROPFIND", "new-directory", headers={"Depth": "0"})[0])
            self.assertEqual(1, sum(method == "MKCOL" for method, _ in faults.calls))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", action="store_true", help="run isolated synthetic loopback tests")
    arguments = parser.parse_args()
    if arguments.run:
        unittest.main(argv=[__file__], verbosity=2)
    else:
        print("Prepared only. Use --run to start temporary loopback-only WsgiDAV contract tests.")
