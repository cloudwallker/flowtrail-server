package dev.flowtrail.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowtrail.api.ReviewQueue;
import dev.flowtrail.api.ReviewRequest;
import dev.flowtrail.api.Run;
import dev.flowtrail.error.ApiException;
import dev.flowtrail.runtime.ExternalOperation;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ReviewStore {
  private final JdbcTemplate jdbc;
  private final RuntimeStore store;
  private final ReceiptVerifier verifier;
  private final ReceiptInbox inbox;
  private final ObjectMapper mapper;

  ReviewStore(
      JdbcTemplate jdbc,
      RuntimeStore store,
      ReceiptVerifier verifier,
      ObjectMapper mapper,
      ReceiptInbox inbox) {
    this.jdbc = jdbc;
    this.store = store;
    this.verifier = verifier;
    this.mapper = mapper;
    this.inbox = inbox;
  }

  // One extra row indicates whether another page is available.
  public List<ReviewQueue.Task> pendingRuns(int offset) {
    return jdbc.query(
        """
        SELECT r.id, w.name, r.finished_at, COUNT(*) AS pending_count
        FROM workflow_run r JOIN workflows w ON w.id=r.workflow_id
        JOIN node_run n ON n.run_id=r.id
        JOIN external_operation o ON o.run_id=n.run_id AND o.node_id=n.node_id
        WHERE r.status='MANUAL_REVIEW' AND n.status='MANUAL_REVIEW' AND o.state='UNKNOWN'
        GROUP BY r.id,w.name,r.finished_at ORDER BY r.finished_at,r.id LIMIT 51 OFFSET ?
        """,
        (rs, n) ->
            new ReviewQueue.Task(
                rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getInt(4)),
        offset);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ReviewQueue list(String id) {
    if (jdbc.queryForList("SELECT id FROM workflow_run WHERE id=?", String.class, id).isEmpty())
      throw ApiException.notFound("Run");
    List<ReviewQueue.Pending> pending =
        jdbc.query(
            """
          SELECT n.node_id,n.attempt_id,o.operation_key,o.request_hash
          FROM workflow_run r JOIN node_run n ON r.id=n.run_id
          JOIN external_operation o ON o.run_id=n.run_id AND o.node_id=n.node_id
          WHERE r.id=? AND r.status='MANUAL_REVIEW'
          AND n.status='MANUAL_REVIEW' AND o.state='UNKNOWN'
          ORDER BY n.position_index
          """,
            (rs, n) ->
                new ReviewQueue.Pending(
                    rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4)),
            id);
    List<ReviewQueue.Entry> audit =
        jdbc.query(
            """
          SELECT seq,node_id,event_type,created_at,payload_json FROM run_event
          WHERE run_id=? AND event_type IN ('REVIEW_CONFIRMED','REVIEW_CONFLICT')
          ORDER BY seq DESC LIMIT 100
          """,
            (rs, n) -> {
              try {
                return new ReviewQueue.Entry(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getTimestamp(4).toInstant(),
                    mapper.readValue(rs.getString(5), new TypeReference<Map<String, Object>>() {}));
              } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException("Cannot read review event");
              }
            },
            id);
    return new ReviewQueue(
        verifier.enabled(), pending, audit, inbox.enabled(), inbox.deliveries(id));
  }

  @Transactional
  public Optional<Run> confirm(String id, String node, ReviewRequest request) {
    String signer = verifier.verify(request.receipt());
    return applyLocked(id, node, request, signer, inbox.lockRun(id), false);
  }

  @Transactional
  public void consume(String id, String node) {
    // A candidate from the unlocked scan may have been applied by another instance.
    String state = inbox.lockRun(id);
    if (!state.equals("MANUAL_REVIEW")) return;
    inbox
        .buffered(id, node)
        .ifPresent(
            receipt -> {
              if (applyLocked(
                      id,
                      node,
                      new ReviewRequest("downstream", receipt),
                      verifier.fingerprint(),
                      state,
                      true)
                  .isEmpty()) {
                throw RuntimeStore.conflict("Receipt is no longer applicable");
              }
            });
  }

  private Optional<Run> applyLocked(
      String id,
      String node,
      ReviewRequest request,
      String signer,
      String state,
      boolean automatic) {
    ReviewRequest.Receipt receipt = request.receipt();
    ExternalOperation operation =
        store.operation(id, node).orElseThrow(() -> ApiException.notFound("External operation"));
    if (!operation.key().equals(id + ":" + node)) throw ApiException.notFound("External operation");
    Map<String, Object> details =
        Map.of(
            "source",
            automatic ? "INBOX" : "MANUAL",
            "reviewer",
            request.reviewer(),
            "receiptId",
            receipt.receiptId(),
            "operationKey",
            receipt.operationKey(),
            "requestHash",
            receipt.requestHash(),
            "responseHash",
            RuntimeStore.digest(receipt.response()),
            "signer",
            signer,
            "signature",
            receipt.signature());

    if (!state.equals("MANUAL_REVIEW")
        || !operation.state().equals("UNKNOWN")
        || !receipt.operationKey().equals(operation.key())
        || !receipt.requestHash().equals(operation.requestHash())
        || !inbox.compatible(id, node, receipt)
        || !isPending(id, node)) {
      store.eventLocked(id, node, null, "REVIEW_CONFLICT", details);
      return Optional.empty();
    }
    int changed =
        jdbc.update(
            """
          UPDATE external_operation SET state='CONFIRMED',response=?
          WHERE run_id=? AND node_id=? AND state='UNKNOWN' AND request_hash=?
          """,
            receipt.response(),
            id,
            node,
            receipt.requestHash());
    int finalized =
        jdbc.update(
            """
          UPDATE node_run SET status='SUCCEEDED',output=?,error=NULL,ready_at=NULL
          WHERE run_id=? AND node_id=? AND status='MANUAL_REVIEW'
          """,
            receipt.response(),
            id,
            node);
    if (changed != 1 || finalized != 1) throw RuntimeStore.conflict("Review state changed");
    inbox.finishLocked(id, node, automatic, receipt, signer);
    // The original attempt really ended in MANUAL_REVIEW or INTERRUPTED. Preserve its history.
    store.eventLocked(id, node, null, "REVIEW_CONFIRMED", details);
    store.eventLocked(id, node, null, "EXTERNAL_CONFIRMED", Map.of("reviewed", true));
    store.eventLocked(
        id, node, null, "NODE_SUCCEEDED", Map.of("reviewed", true, "output", receipt.response()));
    finishReview(id);
    return store.find(id);
  }

  private boolean isPending(String id, String node) {
    return jdbc.queryForObject(
            "SELECT status FROM node_run WHERE run_id=? AND node_id=?", String.class, id, node)
        .equals("MANUAL_REVIEW");
  }

  private void finishReview(String id) {
    List<String> states =
        jdbc.queryForList("SELECT status FROM node_run WHERE run_id=?", String.class, id);
    if (states.contains("MANUAL_REVIEW")) return;
    // Never retry a separate failure on the operator's behalf.
    if (states.contains("FAILED")) {
      jdbc.update(
          "UPDATE workflow_run SET status='FAILED',finished_at=CURRENT_TIMESTAMP WHERE id=?", id);
      store.eventLocked(id, null, null, "RUN_FAILED", Map.of("reviewed", true));
      return;
    }
    jdbc.update(
        "UPDATE node_run SET status='PENDING',ready_at=NULL,error=NULL WHERE run_id=? AND status='SKIPPED'",
        id);
    jdbc.update(
        "UPDATE workflow_run SET status='QUEUED',owner=NULL,lease_until=NULL,finished_at=NULL WHERE id=?",
        id);
    store.eventLocked(id, null, null, "RUN_QUEUED", Map.of("reviewed", true));
  }
}
