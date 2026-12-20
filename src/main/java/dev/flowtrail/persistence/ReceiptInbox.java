package dev.flowtrail.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowtrail.api.ReviewQueue;
import dev.flowtrail.api.ReviewRequest.Receipt;
import dev.flowtrail.error.ApiException;
import dev.flowtrail.runtime.ExternalOperation;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** One durable, verified delivery per external operation. All writers lock the run first. */
@Repository
public class ReceiptInbox {
  public record Acknowledgment(String state, boolean duplicate) {}

  record Candidate(String runId, String nodeId) {}

  private record Slot(
      String state, String signer, String receiptId, String responseHash, String json) {
    boolean matches(String issuer, Receipt receipt) {
      return issuer.equals(signer)
          && receipt.receiptId().equals(receiptId)
          && RuntimeStore.digest(receipt.response()).equals(responseHash);
    }
  }

  private final JdbcTemplate jdbc;
  private final RuntimeStore store;
  private final ObjectMapper mapper;
  private final ReceiptVerifier verifier;
  private final boolean enabled;

  ReceiptInbox(
      JdbcTemplate jdbc,
      RuntimeStore store,
      ObjectMapper mapper,
      ReceiptVerifier verifier,
      @Value("${flowtrail.receipts.enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.store = store;
    this.mapper = mapper;
    this.verifier = verifier;
    this.enabled = enabled;
  }

  boolean enabled() {
    return enabled && verifier.enabled();
  }

  @Transactional
  public Acknowledgment receive(String id, String node, Receipt receipt) {
    if (!enabled())
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "INBOX_DISABLED",
          "Receipt delivery needs explicit opt-in and a trusted public key");
    String issuer = verifier.verify(receipt);
    lockRun(id);
    ExternalOperation operation =
        store.operation(id, node).orElseThrow(() -> ApiException.notFound("External operation"));
    if (!operation.key().equals(id + ":" + node)
        || !operation.key().equals(receipt.operationKey())
        || !operation.requestHash().equals(receipt.requestHash()))
      throw RuntimeStore.conflict("Receipt does not match the frozen request");

    Slot previous = slot(id, node).orElse(null);
    if (previous != null && previous.receiptId() != null) {
      if (!previous.matches(issuer, receipt))
        throw RuntimeStore.conflict("A different receipt already exists for this operation");
      return new Acknowledgment(previous.state(), true);
    }
    if (!operation.state().equals("UNKNOWN")) {
      if (operation.state().equals("CONFIRMED") && receipt.response().equals(operation.response()))
        return new Acknowledgment("ALREADY_CONFIRMED", true);
      throw RuntimeStore.conflict("Operation is not waiting for a receipt");
    }
    String nodeState =
        jdbc.queryForObject(
            "SELECT status FROM node_run WHERE run_id=? AND node_id=?", String.class, id, node);
    if (!List.of("RUNNING", "PENDING", "MANUAL_REVIEW").contains(nodeState))
      throw RuntimeStore.conflict("Resume the failed node before delivering a receipt");

    String hash = RuntimeStore.digest(receipt.response());
    Timestamp now = Timestamp.from(store.now());
    if (previous == null) {
      jdbc.update(
          """
          INSERT INTO receipt_inbox(run_id,node_id,state,receipt_id,signer,response_hash,receipt_json,updated_at)
          VALUES(?,?,'RECEIVED',?,?,?,?,?)
          """,
          id,
          node,
          receipt.receiptId(),
          issuer,
          hash,
          store.json(receipt),
          now);
    } else if (jdbc.update(
            """
          UPDATE receipt_inbox SET state='RECEIVED',receipt_id=?,signer=?,response_hash=?,receipt_json=?,updated_at=?
          WHERE run_id=? AND node_id=? AND state='WAITING'
          """,
            receipt.receiptId(),
            issuer,
            hash,
            store.json(receipt),
            now,
            id,
            node)
        != 1) {
      throw RuntimeStore.conflict("Inbox state changed");
    }
    store.eventLocked(
        id,
        node,
        null,
        "RECEIPT_RECEIVED",
        Map.of("receiptId", receipt.receiptId(), "signer", issuer, "responseHash", hash));
    return new Acknowledgment("RECEIVED", false);
  }

  String lockRun(String id) {
    return jdbc
        .queryForList("SELECT status FROM workflow_run WHERE id=? FOR UPDATE", String.class, id)
        .stream()
        .findFirst()
        .orElseThrow(() -> ApiException.notFound("Run"));
  }

  private Optional<Slot> slot(String id, String node) {
    return jdbc
        .query(
            """
          SELECT state,signer,receipt_id,response_hash,receipt_json
          FROM receipt_inbox WHERE run_id=? AND node_id=?
          """,
            (rs, n) ->
                new Slot(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5)),
            id,
            node)
        .stream()
        .findFirst();
  }

  List<ReviewQueue.Delivery> deliveries(String id) {
    return jdbc.query(
        """
        SELECT node_id,state,receipt_id,updated_at FROM receipt_inbox WHERE run_id=? ORDER BY node_id
        """,
        (rs, n) ->
            new ReviewQueue.Delivery(
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()),
        id);
  }

  List<Candidate> ready() {
    if (!enabled()) return List.of();
    return jdbc.query(
        """
        SELECT i.run_id,i.node_id FROM receipt_inbox i
        JOIN workflow_run r ON i.run_id=r.id
        JOIN node_run n ON i.run_id=n.run_id AND i.node_id=n.node_id
        WHERE i.state='RECEIVED' AND i.signer=? AND r.status='MANUAL_REVIEW'
          AND n.status='MANUAL_REVIEW'
        ORDER BY i.updated_at,i.run_id,i.node_id LIMIT 32
        """,
        (rs, n) -> new Candidate(rs.getString(1), rs.getString(2)),
        verifier.fingerprint());
  }

  // Called in the review transaction, after acquiring the run row lock.
  Optional<Receipt> buffered(String id, String node) {
    if (!enabled()) return Optional.empty();
    return slot(id, node)
        .filter(s -> s.state().equals("RECEIVED") && verifier.fingerprint().equals(s.signer()))
        .map(
            s -> {
              try {
                Receipt r = mapper.readValue(s.json(), Receipt.class);
                if (!s.matches(verifier.verify(r), r))
                  throw new IllegalStateException("Inconsistent receipt");
                return r;
              } catch (JsonProcessingException ex) {
                throw new IllegalStateException("Cannot read receipt");
              }
            });
  }

  boolean compatible(String id, String node, Receipt receipt) {
    return slot(id, node)
        .map(
            s ->
                s.responseHash() == null
                    || s.responseHash().equals(RuntimeStore.digest(receipt.response())))
        .orElse(true);
  }

  void finishLocked(String id, String node, boolean automatic, Receipt receipt, String signer) {
    int changed =
        jdbc.update(
            """
        UPDATE receipt_inbox SET state=?,receipt_json=NULL,updated_at=?,
          receipt_id=COALESCE(receipt_id,?),signer=COALESCE(signer,?),response_hash=COALESCE(response_hash,?)
        WHERE run_id=? AND node_id=? AND state IN ('WAITING','RECEIVED','CONFLICT')
        """,
            automatic ? "APPLIED" : "MANUAL",
            Timestamp.from(store.now()),
            receipt.receiptId(),
            signer,
            RuntimeStore.digest(receipt.response()),
            id,
            node);
    if (automatic && changed != 1) throw RuntimeStore.conflict("Receipt already consumed");
  }
}
