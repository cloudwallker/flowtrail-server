"""Lost response, late downstream receipt and concurrent human review.

Build with mvn clean verify. This optional demo requires Python cryptography.
Run python scripts/review_smoke.py [--mysql] [--interactive]
or python scripts/review_smoke.py --baseline /path/to/pre-review.jar.
"""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import tempfile
import threading
import time
import urllib.error
import urllib.request

from mock_reports import create_server
from recovery_smoke import CLIENT, ROOT, Service, call, read_events


class DemoSigner:
    """The demo issuer can attest only to a row actually committed by mock_reports."""

    def __init__(self):
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
        from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
        self._key = Ed25519PrivateKey.generate()
        der = self._key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
        self.public_key = base64.b64encode(der).decode("ascii")

    def receipt(self, database, operation_key):
        with closing(sqlite3.connect(database)) as db:
            row = db.execute("""
                SELECT r.rowid, b.request_hash, r.response
                FROM reports r JOIN receipt_bindings b USING(operation_key)
                WHERE r.operation_key=?
            """, (operation_key,)).fetchone()
        if not row:
            raise ValueError("No committed report with a request binding")
        receipt_id = "report-" + str(row[0])
        response = json.dumps(json.loads(row[2]), ensure_ascii=False, separators=(",", ":"))
        digest = hashlib.sha256(response.encode("utf-8")).hexdigest()
        message = "\n".join(("flowtrail:confirmed:v1", operation_key, row[1], receipt_id, digest))
        signature = self._key.sign(message.encode("utf-8"))
        return {"operationKey": operation_key, "requestHash": row[1], "receiptId": receipt_id,
                "response": response, "signature": base64.b64encode(signature).decode("ascii")}


def race(url, receipt, barrier=None, second_url=None):
    barrier = barrier or threading.Barrier(2, timeout=10)

    def review(label, endpoint):
        body = json.dumps({"reviewer": label, "receipt": receipt}).encode()
        request = urllib.request.Request(endpoint, body, {"Content-Type": "application/json"})
        barrier.wait()
        try:
            response = CLIENT.open(request, timeout=15)
        except urllib.error.HTTPError as failure:
            response = failure
        with response:
            response.read()
            return response.status

    with ThreadPoolExecutor(max_workers=2) as pool:
        statuses = sorted(pool.map(review, ["desk-A", "desk-B"], [url, second_url or url]))
    assert statuses == [200, 409], statuses
    return statuses


def exercise(service, reports, database, signer, interactive):
    definition = {"name": "Reconcile a missing report receipt", "nodes": [
        {"id": "save", "type": "HTTP", "url": reports + "/reports", "method": "POST",
         "body": "December · report", "headers": {"X-Demo-Drop-Response": "once"}},
        {"id": "publish", "type": "TEXT", "dependsOn": ["save"], "text": "Done: ${save.output}"}
    ]}
    _, run = service.run(definition)
    path = "/api/runs/" + run["id"]
    assert service.result(run)["status"] == "MANUAL_REVIEW"
    call(service.base, path + "/resume", method="POST", expected=202)
    stalled = service.result(run)
    assert stalled["status"] == "MANUAL_REVIEW" and stalled["nodes"][1]["status"] == "SKIPPED"
    evidence = {"afterResume": stalled["status"]}

    if signer:
        url = path + "/reviews/save"
        receipt = signer.receipt(database, run["id"] + ":save")
        pending = call(service.base, path + "/reviews")
        assert pending["enabled"] and len(pending["pending"]) == 1 and not pending["audit"]
        assert pending["pending"][0]["requestHash"] == receipt["requestHash"]
        call(service.base, url, {"reviewer": "desk-A"}, expected=400)
        call(service.base, url, {"reviewer": "desk-A", "receipt": dict(receipt, response="modified")},
             expected=400)
        assert call(service.base, path + "/reviews") == pending
        evidence["missingAndModifiedEvidenceRejected"] = True
        service.stop(force=True)
        service.start()
        assert call(service.base, path + "/reviews") == pending
        if interactive:
            print(service.base + "/?run=" + run["id"], flush=True)
            print(json.dumps(receipt, ensure_ascii=True), flush=True)
            print("Paste the receipt above in the review panel. Ctrl+C to stop (15 minute limit).",
                  flush=True)
            time.sleep(900)
            return
        if service.mysql:
            # Distinct Java processes and JDBC pools sharing only the MySQL runtime.
            peer = service.directory / "peer"
            peer.mkdir()
            shutil.copyfile(service.directory / "server.jar", peer / "server.jar")
            other = Service(peer, True, signer.public_key)
            try:
                other.start()
                assert other.port != service.port
                assert call(other.base, path + "/reviews") == pending
                evidence["reviewHttp"] = race(service.base + url, receipt, second_url=other.base + url)
            finally:
                other.stop()
        else:
            evidence["reviewHttp"] = race(service.base + url, receipt)
        evidence["reviewInstances"] = 2 if service.mysql else 1
        service.stop(force=True)
        service.start()

    final = service.result(run)
    history = call(service.base, path + "/events/history")
    stats = call(reports, "/stats")
    assert stats["postCalls"] == stats["writes"] == stats["reportCount"] == 1, stats
    evidence.update(status=final["status"], postCalls=stats["postCalls"], writes=stats["writes"],
                    reviewCommits=sum(e["type"] == "REVIEW_CONFIRMED" for e in history),
                    successorCommits=sum(e["nodeId"] == "publish" and e["type"] == "NODE_SUCCEEDED"
                                         for e in history))
    assert evidence["reviewCommits"] == evidence["successorCommits"] == int(bool(signer)), evidence
    if signer:
        assert final["status"] == "SUCCEEDED", final
        assert final["nodes"][1]["output"] == "Done: " + receipt["response"]
        assert len(final["nodes"][1]["attempts"]) == 1
        assert final["nodes"][0]["attempts"] == stalled["nodes"][0]["attempts"]
        reviews = call(service.base, path + "/reviews")
        assert not reviews["pending"]
        assert [e["type"] for e in reviews["audit"]] == ["REVIEW_CONFLICT", "REVIEW_CONFIRMED"]
        assert {e["details"]["reviewer"] for e in reviews["audit"]} == {"desk-A", "desk-B"}
        evidence["reviewConflicts"] = 1
        evidence["processKills"] = 2
    else:
        assert final["status"] == "MANUAL_REVIEW"
    return evidence


def two_writes(service, reports, database, signer, first):
    before = call(reports, "/stats")
    nodes = [{"id": name, "type": "HTTP", "url": reports + "/reports", "method": "POST",
              "headers": {"X-Demo-Drop-Response": "once"}, "timeoutMs": 10000, "body": name}
             for name in ("east", "west")]
    nodes.append({"id": "join", "type": "TEXT", "dependsOn": ["east", "west"],
                  "text": "${east.output} | ${west.output}"})
    _, run = service.run({"name": "Two delayed receipts", "nodes": nodes})
    path = "/api/runs/" + run["id"]

    def board():
        return call(service.base, path + "/reviews")

    def events():
        return call(service.base, path + "/events/history")

    assert service.result(run)["status"] == "MANUAL_REVIEW"
    assert len(board()["pending"]) == 2
    inbox = call(service.base, "/api/reviews/pending")
    assert any(item["runId"] == run["id"] and item["pendingCount"] == 2 for item in inbox)
    slips = {node: signer.receipt(database, run["id"] + ":" + node) for node in ("east", "west")}
    call(service.base, path + "/reviews/west", {"reviewer": "desk-A", "receipt": slips["east"]},
         expected=409)
    assert len(board()["pending"]) == 2
    cursor = events()[-1]["seq"]

    def compete(node, barrier=None):
        return race(service.base + path + "/reviews/" + node, slips[node], barrier)

    if first:
        other = "west" if first == "east" else "east"
        compete(first)
        if first == "east":
            service.stop(force=True)
            service.start()
        assert service.result(run)["status"] == "MANUAL_REVIEW"
        assert [item["nodeId"] for item in board()["pending"]] == [other]
        assert not any(e["nodeId"] == "join" and e["type"] == "NODE_STARTED" for e in events())
        compete(other)
    else:
        barrier = threading.Barrier(4, timeout=10)
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(lambda node: compete(node, barrier), slips))
    final = service.result(run)
    assert final["status"] == "SUCCEEDED" and not board()["pending"]
    assert all(item["runId"] != run["id"] for item in call(service.base, "/api/reviews/pending"))
    assert final["nodes"][-1]["output"] == slips["east"]["response"] + " | " + slips["west"]["response"]
    history = events()
    replay = read_events(service.base, run["id"], after=cursor)
    assert replay == [e for e in history if e["seq"] > cursor]
    assert [e["seq"] for e in history] == list(range(1, len(history) + 1))
    assert sum(e["type"] == "REVIEW_CONFIRMED" for e in history) == 2
    assert sum(e["type"] == "REVIEW_CONFLICT" for e in history) == 3
    assert sum(e["type"] == "NODE_SUCCEEDED" and e["nodeId"] == "join" for e in history) == 1
    after = call(reports, "/stats")
    assert after["postCalls"] - before["postCalls"] == after["writes"] - before["writes"] == 2
    return {"first": first or "concurrent", "postCalls": 2, "writes": 2, "confirmed": 2,
            "conflicts": 3, "join": 1, "replayedEvents": len(replay), "restart": first == "east"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mysql", action="store_true")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--baseline", type=Path, help="Compare using a pre-review server JAR")
    mode.add_argument("--interactive", action="store_true")
    args = parser.parse_args()
    archive = args.baseline or ROOT / "target" / "flowtrail-server.jar"
    if not archive.is_file():
        parser.error("Missing server JAR. Run mvn clean verify first.")
    signer = None if args.baseline else DemoSigner()
    name = ("baseline-" if args.baseline else "") + ("mysql" if args.mysql else "h2")
    target = ROOT / "target"
    target.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="review-", dir=target) as directory:
        directory = Path(directory)
        shutil.copyfile(archive, directory / "server.jar")
        database = directory / "reports.sqlite"
        # Both writes commit before either response is dropped. No timing sleeps.
        both_saved = threading.Barrier(2, timeout=8)

        def before_drop(key):
            if key.endswith((":east", ":west")):
                both_saved.wait()

        reports = create_server("127.0.0.1", 0, database, before_drop=before_drop)
        thread = threading.Thread(target=reports.serve_forever, daemon=True)
        thread.start()
        service = Service(directory, args.mysql, signer.public_key if signer else None)
        try:
            service.start()
            base = "http://127.0.0.1:" + str(reports.server_port)
            result = exercise(service, base, database, signer, args.interactive)
            if result:
                if signer:
                    result["twoWrites"] = [two_writes(service, base, database, signer, first)
                                           for first in ("east", "west", None)]
                    assert not both_saved.broken
                text = json.dumps(result, indent=2)
                (target / ("review-" + name + ".json")).write_text(text + "\n", encoding="utf-8")
                print(text)
        except KeyboardInterrupt:
            if not args.interactive:
                raise
        except BaseException:
            service.stop(force=True)
            if (directory / "server.log").exists():
                shutil.copyfile(directory / "server.log", target / ("review-failure-" + name + ".log"))
            raise
        finally:
            service.stop()
            reports.shutdown()
            reports.server_close()
            thread.join(timeout=2)


if __name__ == "__main__":
    main()
