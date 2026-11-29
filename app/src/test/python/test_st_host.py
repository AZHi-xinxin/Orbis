"""Process-lifetime tests with a synthetic ST stack, never a user's installed instance."""
import importlib.util
import json
from pathlib import Path
import os
import select
import signal
import subprocess
import sys
import tempfile
import time
import unittest

HOST = Path(__file__).resolve().parents[2] / 'main/assets/orbis-st-host.py'
FAKE_OPS = '''import json, os, signal, sys, time
from pathlib import Path
def load_private_config(path, root=None):
    config = json.loads(path.read_text())
    if config.get("fault") == "load_config": raise ValueError("synthetic-private-secret")
    return config
def check_ports_stopped(config):
    if config.get("occupied"): raise ValueError("synthetic-private-secret")
def child_environment(config):
    if config.get("fault") == "build_environment": raise ValueError("synthetic-private-secret")
    return dict(os.environ)
if __name__ == "__main__":
    config = load_private_config(Path(sys.argv[-1]))
    Path(config["marker"]).write_text(str(os.getpid()))
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    while True: time.sleep(.05)
'''

class HostTests(unittest.TestCase):
    def start(self, *, healthy=True, occupied=False, fault=None):
        temp = tempfile.TemporaryDirectory(); self.addCleanup(temp.cleanup)
        root = Path(temp.name); source = root/'source'; (source/'scripts').mkdir(parents=True)
        (source/'scripts/stiller_ops.py').write_text(FAKE_OPS)
        if fault == "load_entry":
            (source/'scripts/stiller_ops.py').write_text('raise ValueError("synthetic-private-secret")')
        marker = root/'pid'
        config = root/'config.json'; config.write_text(json.dumps(dict(marker=str(marker), occupied=occupied, fault=fault,
            STBRAIN_MCP_TOKEN='synthetic-private-secret', STBRAIN_GATEWAY_PORT='bad-port' if fault == 'publish_ready' else '18861', STBRAIN_MCP_PORT='18862')))
        driver = root/'driver.py'; driver.write_text('''import importlib.util, sys
s = importlib.util.spec_from_file_location("host", sys.argv[1]); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
if sys.argv[5] == "spawn_stack":
    def fail_spawn(*args, **kwargs): raise OSError("synthetic-private-secret")
    m.subprocess.Popen = fail_spawn
raise SystemExit(m.supervise(sys.argv[2], sys.argv[3], health_check=lambda _: sys.argv[4]=="yes", startup_seconds=.3, interval=.05))
''')
        target_source = source/'missing-private-source' if fault == 'resolve_source' else source
        child = subprocess.Popen([sys.executable,'-B',str(driver),str(HOST),str(target_source),str(config),'yes' if healthy else 'no',fault or ''],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.addCleanup(lambda: self.cleanup(child))
        return child, marker
    @staticmethod
    def cleanup(child):
        if child.poll() is None:
            child.stdin.close()
            try: child.wait(timeout=5)
            except subprocess.TimeoutExpired: child.kill(); child.wait()
        for stream in (child.stdin, child.stdout, child.stderr): stream.close()
    def read_to(self, child, state):
        lines=[]; end=time.monotonic()+6
        while time.monotonic()<end:
            if select.select([child.stdout],[],[],.2)[0]:
                line=child.stdout.readline()
                if not line: break
                lines.append(line)
                if json.loads(line)['state']==state: return b''.join(lines)
        self.fail('no '+state+' frame')
    def assert_child_gone(self, marker):
        pid=int(marker.read_text())
        with self.assertRaises(ProcessLookupError): os.kill(pid,0)
    def test_survives_return_then_eof_stops_only_owned_stack(self):
        child,marker=self.start(); output=self.read_to(child,'ready')
        time.sleep(.15); self.assertIsNone(child.poll())
        # Another process is never signalled by the host.
        unrelated=subprocess.Popen([sys.executable,'-c','import time; time.sleep(20)'])
        try:
            child.stdin.close(); child.wait(timeout=6)
            output+=child.stdout.read(); self.assertNotIn(b'synthetic-private-secret', output+child.stderr.read())
            self.assert_child_gone(marker); self.assertIsNone(unrelated.poll())
        finally: unrelated.terminate(); unrelated.wait()
    def test_signal_stops_stack_and_reports_no_credentials(self):
        child,marker=self.start(); self.read_to(child,'ready'); child.send_signal(signal.SIGTERM)
        child.wait(timeout=6); self.assert_child_gone(marker)
    def test_startup_failure_never_reports_ready_and_cleans_children(self):
        child,marker=self.start(healthy=False); child.wait(timeout=6)
        output=child.stdout.read(); self.assertNotIn(b'"ready"',output); self.assertIn(b'st_startup_timeout',output)
        self.assert_child_gone(marker)
    def test_occupied_port_fails_before_start(self):
        child,marker=self.start(occupied=True); child.wait(timeout=6)
        output=child.stdout.read()+child.stderr.read(); self.assertFalse(marker.exists())
        self.assertIn(b'st_start_failed',output); self.assertNotIn(b'synthetic-private-secret',output)
        self.assertIn(b'"failure_stage": "check_ports"', output)

    def test_early_failure_stages_are_fixed_and_do_not_start_a_stack(self):
        for stage in ('resolve_source', 'load_entry', 'load_config', 'build_environment', 'spawn_stack'):
            with self.subTest(stage=stage):
                child, marker = self.start(fault=stage)
                child.wait(timeout=6)
                output = child.stdout.read()
                frames = [json.loads(line) for line in output.splitlines()]
                failed = [frame for frame in frames if frame['state'] == 'failed']
                self.assertEqual([dict(state='failed', code='st_start_failed', failure_stage=stage)], failed)
                self.assertFalse(marker.exists())
                self.assertNotIn(b'synthetic-private-secret', output + child.stderr.read())
                self.assertNotIn(b'missing-private-source', output)

    def test_health_result_failure_is_not_mislabeled_as_startup_timeout(self):
        child, marker = self.start(fault='publish_ready')
        child.wait(timeout=6)
        output = child.stdout.read()
        self.assertIn(b'"failure_stage": "publish_ready"', output)
        self.assertNotIn(b'"ready"', output)
        self.assertNotIn(b'st_startup_timeout', output)
        self.assertNotIn(b'synthetic-private-secret', output + child.stderr.read())
        if marker.exists(): self.assert_child_gone(marker)

    def test_success_frames_do_not_carry_stale_failure_stages(self):
        child, marker = self.start()
        output = self.read_to(child, 'ready')
        self.assertNotIn(b'failure_stage', output)
        child.stdin.close(); child.wait(timeout=6)

if __name__ == '__main__': unittest.main()
