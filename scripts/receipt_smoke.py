"""Exercise delayed 202 jobs, callbacks before 202, process death and duplicate delivery.

Build first with mvn clean verify. Requires Python 3.10+ and cryptography.
See README for --interactive, --baseline and the dedicated --mysql test database.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import shutil
import sqlite3
import tempfile
import threading
import urllib.error
import urllib.request

from recovery_smoke import ROOT, CLIENT, Service, call, read_events, until
from review_smoke import DemoSigner


class AsyncReports:
    """Accept into a queue first. Only the explicit commit step writes a final report."""

    def __init__(self, database):
        self.database = database
        self.release = threading.Event()
        self.release.set()
        with self.connect() as db:
            db.executescript("""
                CREATE TABLE jobs(operation_key TEXT PRIMARY KEY, request_hash TEXT, body TEXT);
                CREATE TABLE requests(method TEXT, operation_key TEXT);
                CREATE TABLE reports(operation_key TEXT PRIMARY KEY, response TEXT);
                CREATE TABLE receipt_bindings(operation_key TEXT PRIMARY KEY, request_hash TEXT);
            """)

    @contextmanager
    def connect(self):
        with closing(sqlite3.connect(self.database)) as db, db:
            yield db

    def accept(self, key, request_hash, body):
        with self.connect() as db:
            db.execute("INSERT INTO requests VALUES ('POST',?)", (key,))
            db.execute("INSERT OR IGNORE INTO jobs VALUES (?,?,?)", (key, request_hash, body))

    def counts(self, key):
        with self.connect() as db:
            return {
                "postCalls": db.execute("SELECT COUNT(*) FROM requests WHERE method='POST' AND operation_key=?",
                                        (key,)).fetchone()[0],
                "writes": db.execute("SELECT COUNT(*) FROM reports WHERE operation_key=?", (key,)).fetchone()[0],
                "lookups": db.execute("SELECT COUNT(*) FROM requests WHERE method='GET'").fetchone()[0],
            }

    def commit(self, key, signer):
        with self.connect() as db:
            digest, body = db.execute("SELECT request_hash,body FROM jobs WHERE operation_key=?", (key,)).fetchone()
            result = json.dumps({"status": "SAVED", "report": body}, ensure_ascii=False)
            db.execute("INSERT INTO reports VALUES (?,?)", (key, result))
            db.execute("INSERT INTO receipt_bindings VALUES (?,?)", (key, digest))
        return signer.receipt(self.database, key)

    @contextmanager
    def serve(self):
        reports = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"])).decode()
                key = self.headers["Idempotency-Key"]
                reports.accept(key, self.headers["X-FlowTrail-Request-Hash"], body)
                # The early callback case holds the HTTP response until a durable receipt exists.
                reports.release.wait(30)
                try:
                    self.send_response(202)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(b'{"status":"ACCEPTED"}')
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                    pass

            def do_GET(self):
                with reports.connect() as db:
                    db.execute("INSERT INTO requests VALUES ('GET',?)", (self.path,))
                self.send_response(404)
                self.end_headers()

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as http:
            thread = threading.Thread(target=http.serve_forever, daemon=True)
            thread.start()
            try:
                self.base = f"http://127.0.0.1:{http.server_port}"
                yield self
            finally:
                self.release.set()
                http.shutdown()
                thread.join(timeout=2)


def submit(service, reports):
    _, run = service.run({"name": "报告提交后等待签名回执", "nodes": [
        {"id": "save", "type": "HTTP", "method": "POST", "url": reports.base + "/reports",
         "timeoutMs": 30000, "body": "December report",
         "idempotency": {"supported": True, "lookupUrl": reports.base + "/by-key/{key}"}},
        {"id": "publish", "type": "TEXT", "dependsOn": ["save"], "text": "Done: ${save.output}"}
    ]})
    return run, "/api/runs/" + run["id"], run["id"] + ":save"


def race(participants):
    barrier = threading.Barrier(len(participants), timeout=10)

    def post(request):
        url, value = request
        data = json.dumps(value, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(url, data, {"Content-Type": "application/json"})
        barrier.wait()
        try:
            response = CLIENT.open(req, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            response.read()
            return response.status

    with ThreadPoolExecutor(max_workers=len(participants)) as pool:
        return list(pool.map(post, participants))


def verify(service, reports, path, key, receipt):
    final = until(lambda: call(service.base, path), lambda run: run["status"] == "SUCCEEDED")
    assert final["nodes"][1]["output"] == "Done: " + receipt["response"]
    assert len(final["nodes"][1]["attempts"]) == 1
    history = call(service.base, path + "/events/history")
    assert [e["seq"] for e in history] == list(range(1, len(history) + 1))
    assert read_events(service.base, final["id"]) == history
    audit = call(service.base, path + "/reviews")
    assert not audit["pending"]
    evidence = reports.counts(key)
    evidence.update(
        confirmations=sum(e["type"] == "REVIEW_CONFIRMED" for e in history),
        successorCommits=sum(e["nodeId"] == "publish" and e["type"] == "NODE_SUCCEEDED" for e in history),
        admissions=sum(e["type"] == "RECEIPT_RECEIVED" for e in history),
        finalDelivery=audit["deliveries"][0]["state"],
        interrupted=sum(e["type"] == "NODE_INTERRUPTED" for e in history),
        historyEvents=len(history))
    assert evidence["lookups"] == 0
    assert evidence["postCalls"] == evidence["writes"] == 1
    assert evidence["confirmations"] == evidence["successorCommits"] == 1
    assert evidence["admissions"] <= 1
    return evidence


def delayed(service, peer, reports, signer, args):
    run, path, key = submit(service, reports)
    first = service.result(run)
    evidence = dict(statusBeforeCommit=first["status"], writesBeforeCommit=reports.counts(key)["writes"],
                    prematurePublishes=len(first["nodes"][1]["attempts"]))
    assert evidence["writesBeforeCommit"] == 0
    if args.baseline:
        assert first["status"] == "SUCCEEDED" and evidence["prematurePublishes"] == 1
        assert first["nodes"][1]["output"] == 'Done: {"status":"ACCEPTED"}'
        reports.commit(key, signer)
        return {**evidence, **reports.counts(key)}
    assert first["status"] == "MANUAL_REVIEW" and evidence["prematurePublishes"] == 0
    queue = call(service.base, path + "/reviews")
    assert queue["inboxEnabled"] and queue["deliveries"][0]["state"] == "WAITING"
    call(service.base, path + "/resume", method="POST", expected=202)
    assert service.result(run)["status"] == "MANUAL_REVIEW"
    assert reports.counts(key) == {"postCalls": 1, "writes": 0, "lookups": 0}
    if args.interactive:
        print(service.base + "/?run=" + run["id"], flush=True)
        input("HTTP 202 仅表示接单。当前报告 0 份，后继执行 0 次。查看页面后按回车，提交报告并发送两份相同回执。")
    receipt = reports.commit(key, signer)
    endpoint = path + "/receipts/save"
    call(service.base, endpoint, dict(receipt, response="tampered"), expected=400)
    assert call(service.base, path + "/reviews")["deliveries"] == queue["deliveries"]
    assert service.result(run)["status"] == "MANUAL_REVIEW"
    codes = race([(s.base + endpoint, receipt) for s in (service, peer)])
    assert sorted(codes) == [200, 202], codes
    evidence.update(deliveries=sorted(codes), tampered=400, **verify(service, reports, path, key, receipt))
    assert evidence["finalDelivery"] == "APPLIED" and evidence["admissions"] == 1
    cursor = call(service.base, path + "/events/history")
    ack = call(peer.base, endpoint, receipt)
    assert ack == {"state": "APPLIED", "duplicate": True}
    assert call(service.base, path + "/events/history") == cursor
    if args.interactive:
        input("签名回执已生效。实际写入 1 次，重复回执未再次发布。按回车退出。")
    return evidence


def early(service, peer, reports, signer, kill):
    reports.release.clear()
    try:
        run, path, key = submit(service, reports)
        until(lambda: reports.counts(key), lambda stats: stats["postCalls"] == 1)
        receipt = reports.commit(key, signer)
        result = call(peer.base, path + "/receipts/save", receipt, expected=202)
        assert result == {"state": "RECEIVED", "duplicate": False}
        assert call(service.base, path)["status"] == "RUNNING"
        assert call(service.base, path + "/reviews")["deliveries"][0]["state"] == "RECEIVED"
        if kill:
            service.stop(force=True)
            if peer is not service:
                peer.stop(force=True)
    finally:
        reports.release.set()
    if kill:
        service.start()
        if peer is not service:
            peer.start()
    evidence = verify(service, reports, path, key, receipt)
    assert evidence["finalDelivery"] == "APPLIED" and evidence["admissions"] == 1
    if kill:
        assert evidence["interrupted"] >= 1
    return evidence


def manual_race(service, peer, reports, signer):
    run, path, key = submit(service, reports)
    assert service.result(run)["status"] == "MANUAL_REVIEW"
    receipt = reports.commit(key, signer)
    codes = race([(service.base + path + "/receipts/save", receipt),
                  (peer.base + path + "/reviews/save", {"reviewer": "desk-A", "receipt": receipt})])
    assert codes[0] in (200, 202) and codes[1] in (200, 409), codes
    result = verify(service, reports, path, key, receipt)
    assert result["finalDelivery"] in ("APPLIED", "MANUAL")
    return {**result, "callbackHttp": codes[0], "manualHttp": codes[1]}


def batch(service, peer, reports, signer, baseline):
    # More requests than the single-instance coordinator's 32 session slots.
    # All 64 jobs must reach the gate without releasing a single report.
    jobs = [submit(service, reports) for _ in range(64)]
    with ThreadPoolExecutor(max_workers=2) as pool:
        paused = list(pool.map(lambda job: service.result(job[0]), jobs))
        expected = "SUCCEEDED" if baseline else "MANUAL_REVIEW"
        assert all(snapshot["status"] == expected for snapshot in paused)
        rows = [{"runId": run["id"], "before": snapshot["status"],
                 "premature": len(snapshot["nodes"][1]["attempts"]),
                 "writesBefore": reports.counts(key)["writes"]}
                for (run, _, key), snapshot in zip(jobs, paused)]
        assert all(row["premature"] == int(bool(baseline)) and row["writesBefore"] == 0 for row in rows)
        signed = [reports.commit(key, signer) for _, _, key in jobs]
        if not baseline:
            def deliver(job, receipt):
                endpoint = job[1] + "/receipts/save"
                codes = race([(s.base + endpoint, receipt) for s in (service, peer)])
                assert sorted(codes) == [200, 202]
                return sorted(codes)

            for row, codes in zip(rows, pool.map(deliver, jobs, signed)):
                row["deliveries"] = codes

        def finish(job, receipt):
            run, path, key = job
            if baseline:
                counts = reports.counts(key)
                assert counts == {"postCalls": 1, "writes": 1, "lookups": 0}
                return counts
            result = verify(service, reports, path, key, receipt)
            assert result["finalDelivery"] == "APPLIED" and result["admissions"] == 1
            return result

        for row, stats in zip(rows, pool.map(finish, jobs, signed)):
            row.update(stats)
    fields = ["premature", "writesBefore", "postCalls", "writes", "lookups"]
    if not baseline:
        fields += ["admissions", "confirmations", "successorCommits"]
    totals = {name: sum(row[name] for row in rows) for name in fields}
    return {"jobs": len(rows), "totals": totals, "rows": rows}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--interactive", action="store_true")
    modes.add_argument("--baseline", type=Path, help="An older JAR that treated HTTP 202 as final")
    parser.add_argument("--mysql", action="store_true")
    parser.add_argument("--batch", action="store_true", help="Also hold 64 reports and replay each delivery twice")
    args = parser.parse_args()
    if args.interactive and args.batch:
        parser.error("Use --batch without --interactive.")
    if not __debug__:
        parser.error("Run without -O so checks stay enabled.")
    target = ROOT / "target"
    target.mkdir(exist_ok=True)
    archive = args.baseline or target / "flowtrail-server.jar"
    signer = DemoSigner()
    with tempfile.TemporaryDirectory(prefix="receipts-", dir=target) as raw:
        folder = Path(raw)
        shutil.copyfile(archive, folder / "server.jar")
        service = Service(folder, args.mysql, signer.public_key, receipt_inbox=True)
        peer = service
        with AsyncReports(folder / "reports.sqlite").serve() as reports:
            try:
                service.start()
                if args.mysql and not args.baseline:
                    other = folder / "peer"
                    other.mkdir()
                    shutil.copyfile(archive, other / "server.jar")
                    peer = Service(other, True, signer.public_key, receipt_inbox=True)
                    peer.start()
                results = {"instances": 1 if service is peer else 2,
                           "delayed": delayed(service, peer, reports, signer, args)}
                if not args.baseline and not args.interactive:
                    results["early"] = early(service, peer, reports, signer, False)
                    results["earlyRestart"] = early(service, peer, reports, signer, True)
                    results["manualRace"] = manual_race(service, peer, reports, signer)
                if args.batch:
                    results["batch"] = batch(service, peer, reports, signer, args.baseline)
                text = json.dumps(results, ensure_ascii=False, indent=2)
                mode = "mysql" if args.mysql else "h2"
                variant = "baseline-" if args.baseline else "interactive-" if args.interactive else ""
                (target / f"receipt-{variant}{mode}.json").write_text(text + "\n", encoding="utf-8")
                if args.batch:
                    del results["batch"]["rows"]
                print(json.dumps(results, ensure_ascii=False, indent=2))
            finally:
                if peer is not service:
                    peer.stop()
                service.stop()


if __name__ == "__main__":
    main()
