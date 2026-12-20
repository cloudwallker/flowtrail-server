"""Exercise the packaged server over real loopback SSE connections, using a temporary H2 database.

Build the JAR first with mvn clean verify, then run python scripts/sse_smoke.py.
"""
import json
import shutil
import tempfile
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from recovery_smoke import CLIENT, ROOT, Service, call, read_events


def connect(url, timeout=6):
    return CLIENT.open(urllib.request.Request(url, headers={"Accept": "text/event-stream"}),
                       timeout=timeout)


def exercise(service):
    # Hold one HTTP node without producing any events until all clients are attached.
    waiting = threading.Event()
    release = threading.Event()

    class Gate(BaseHTTPRequestHandler):
        def do_GET(self):
            waiting.set()
            release.wait(timeout=28)
            self.send_response(200)
            self.send_header("Content-Length", "2")
            self.end_headers()
            self.wfile.write(b"ok")

        def log_message(self, *_):
            pass

    gate = ThreadingHTTPServer(("127.0.0.1", 0), Gate)
    thread = threading.Thread(target=gate.serve_forever, daemon=True)
    thread.start()
    clients = []
    lock = threading.Lock()
    try:
        _, run = service.run({"name": "SSE capacity", "nodes": [
            {"id": "gate", "type": "HTTP", "url": f"http://127.0.0.1:{gate.server_port}/wait",
             "timeoutMs": 30000}
        ]})
        assert waiting.wait(timeout=4)
        base = f"/api/runs/{run['id']}/events"
        prefix = call(service.base, base + "/history")
        cursor = prefix[-1]["seq"]
        endpoint = service.base + base + "?after=" + str(cursor)

        def attach(_):
            response = connect(endpoint)
            with lock:
                clients.append(response)
            assert response.status == 200
            assert response.readline().startswith(b":"), "Idle streams must not advance the event ID"

        with ThreadPoolExecutor(max_workers=10) as pool:
            list(pool.map(attach, range(40)))

        try:
            with connect(endpoint):
                raise AssertionError("The 41st connection was admitted")
        except urllib.error.HTTPError as ex:
            with ex:
                assert ex.code == 429
                assert json.load(ex)["code"] == "SSE_CAPACITY"

        clients.pop().close()
        started = time.monotonic()
        while True:
            try:
                attach(None)
                break
            except urllib.error.HTTPError as ex:
                with ex:
                    assert ex.code == 429
                if time.monotonic() - started > 15:
                    raise AssertionError("Client disconnect did not release a slot while the run was idle")
                time.sleep(0.15)
        assert len(clients) == 40
        assert call(service.base, base + "/history") == prefix, "Heartbeats must not enter history"
        release.set()
        assert service.result(run)["status"] == "SUCCEEDED"
        events = call(service.base, base + "/history")
        expected = [event["seq"] for event in events if event["seq"] > cursor]
        assert expected and events[-1]["type"] == "RUN_SUCCEEDED"
        for response in clients:
            seen = [int(line[3:]) for line in response if line.startswith(b"id:")]
            assert seen == expected, "Missing or duplicate event after an idle interval"
        replay = read_events(service.base, run["id"], after=cursor)
        assert replay == events[len(prefix):]
        print(json.dumps({"live": len(clients), "excessStatus": 429, "reclaimedWhileIdle": True,
                          "eventsBefore": len(prefix), "eventsAfter": len(expected),
                          "allTailsExact": True, "replayMatchesHistory": True}, sort_keys=True))
    finally:
        release.set()
        for response in clients:
            response.close()
        gate.shutdown()
        gate.server_close()
        thread.join(timeout=2)


def main():
    with tempfile.TemporaryDirectory(prefix="flowtrail-sse-") as temp:
        directory = Path(temp)
        shutil.copyfile(ROOT / "target" / "flowtrail-server.jar", directory / "server.jar")
        service = Service(directory, False)
        try:
            service.start()
            exercise(service)
        finally:
            service.stop()


if __name__ == "__main__":
    main()
