package dev.flowtrail;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowtrail.api.*;
import dev.flowtrail.api.ReviewRequest.Receipt;
import dev.flowtrail.execution.ManualReviewException;
import dev.flowtrail.persistence.*;
import dev.flowtrail.runtime.*;
import dev.flowtrail.service.FlowTrailService;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:receipt-inbox;DB_CLOSE_DELAY=-1",
      "spring.datasource.hikari.maximum-pool-size=3",
      "spring.datasource.hikari.connection-timeout=1500",
      "flowtrail.runtime.enabled=false",
      "flowtrail.receipts.enabled=true"
    })
@AutoConfigureMockMvc
class ReceiptInboxTest {
  static final KeyPair ISSUER = ReviewStoreTest.signingKey();
  @Autowired JdbcTemplate jdbc;
  @Autowired RuntimeStore store;
  @Autowired ReviewStore reviews;
  @Autowired ReceiptInbox inbox;
  @Autowired FlowTrailService service;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;

  @DynamicPropertySource
  static void trust(DynamicPropertyRegistry props) {
    props.add(
        "flowtrail.review.public-key",
        () -> Base64.getEncoder().encodeToString(ISSUER.getPublic().getEncoded()));
  }

  record Attempt(String id, Lease lease, int number, ExternalOperation operation) {}

  Attempt start() {
    String url = "http://127.0.0.1:1/save";
    var workflow =
        service.createWorkflow(
            new WorkflowRequest(
                "Delivery",
                List.of(
                    new NodeDefinition(
                        "save",
                        NodeType.HTTP,
                        List.of(),
                        null,
                        url,
                        "POST",
                        Map.of(),
                        "report",
                        1000),
                    new NodeDefinition(
                        "done",
                        NodeType.TEXT,
                        List.of("save"),
                        "${save.output}",
                        null,
                        null,
                        Map.of(),
                        null,
                        null))));
    String id = service.executeWorkflow(workflow.id(), new RunRequest(Map.of()), null).id();
    Lease lease = store.claim(id, "sender", 60).orElseThrow();
    int attempt = store.begin(lease, "save", "input");
    ExternalOperation op =
        store.prepare(
            lease, "save", new FrozenRequest("POST", url, "report", Map.of(), 1000, null, false));
    store.operationState(lease, "save", "UNKNOWN", null, false);
    return new Attempt(id, lease, attempt, op);
  }

  void park(Attempt a) {
    store.awaitReceipt(a.lease(), "save");
    store.complete(a.lease(), "save", a.number(), NodeStatus.MANUAL_REVIEW, null, "Accepted", 1, 0);
    assertThat(store.settle(a.lease())).isTrue();
    assertThat(store.find(a.id()).orElseThrow().status()).isEqualTo(RunStatus.MANUAL_REVIEW);
  }

  Receipt proof(Attempt a, String response) throws Exception {
    return signed(a.operation().key(), a.operation().requestHash(), response, ISSUER);
  }

  Receipt signed(String key, String hash, String response, KeyPair issuer) throws Exception {
    Signature s = Signature.getInstance("Ed25519");
    s.initSign(issuer.getPrivate());
    s.update(
        String.join(
                "\n", "flowtrail:confirmed:v1", key, hash, "done-1", RuntimeStore.digest(response))
            .getBytes(StandardCharsets.UTF_8));
    return new Receipt(key, hash, "done-1", response, Base64.getEncoder().encodeToString(s.sign()));
  }

  ResultActions send(Attempt a, Object payload) throws Exception {
    return mvc.perform(
        post("/api/runs/{id}/receipts/save", a.id())
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(payload)));
  }

  String state(Attempt a) {
    var deliveries = reviews.list(a.id()).deliveries();
    assertThat(deliveries).hasSize(1);
    return deliveries.getFirst().state();
  }

  @Test
  void allThreeNestedReadsAndWriteReadbackWorkWithOneConnection() throws Exception {
    // Reserve two slots here only. The competing consumers below have all three connections.
    var dataSource = Objects.requireNonNull(jdbc.getDataSource());
    try (var first = dataSource.getConnection();
        var second = dataSource.getConnection()) {
      var a = start();
      park(a);
      var queue = store.find(a.id()).orElseThrow();
      assertThat(store.list(queue.workflowId())).containsExactly(queue);
      assertThat(store.snapshot(a.id()).run()).isEqualTo(queue);
      var result =
          reviews
              .confirm(a.id(), "save", new ReviewRequest("desk", proof(a, "done")))
              .orElseThrow();
      assertThat(result.status()).isEqualTo(RunStatus.QUEUED);
      assertThat(store.find(a.id()).orElseThrow()).isEqualTo(result);
      var delivery = reviews.list(a.id()).deliveries().getFirst();
      assertThat(delivery.state()).isEqualTo("MANUAL");
      assertThat(delivery.receiptId()).isEqualTo("done-1");
      assertThat(inbox.receive(a.id(), "save", proof(a, "done")).duplicate()).isTrue();
    }
  }

  @Test
  void failedAcceptanceEventStillFencesResendAndAllowsReview() throws Exception {
    Attempt a = start();
    jdbc.execute(
        "ALTER TABLE run_event ADD CONSTRAINT fail_acceptance CHECK (run_id <> '"
            + a.id()
            + "' OR event_type <> 'EXTERNAL_ACCEPTED')");
    try {
      assertThatThrownBy(() -> store.awaitReceipt(a.lease(), "save"))
          .isInstanceOf(ManualReviewException.class);
    } finally {
      jdbc.execute("ALTER TABLE run_event DROP CONSTRAINT fail_acceptance");
    }
    assertThat(state(a)).isEqualTo("WAITING");
    store.complete(a.lease(), "save", a.number(), NodeStatus.MANUAL_REVIEW, null, "Accepted", 1, 0);
    assertThat(store.settle(a.lease())).isTrue();
    inbox.receive(a.id(), "save", proof(a, "done"));
    reviews.consume(a.id(), "save");
    assertThat(state(a)).isEqualTo("APPLIED");
  }

  @Test
  void rejectsAnUnknownWriteOnAFailedNodeUntilResumed() throws Exception {
    Attempt a = start();
    store.complete(a.lease(), "save", a.number(), NodeStatus.FAILED, null, "Failed", 1, 0);
    assertThat(store.settle(a.lease())).isTrue();
    send(a, proof(a, "done")).andExpect(status().isConflict());
    assertThat(reviews.list(a.id()).deliveries()).isEmpty();
    service.resume(a.id());
    send(a, proof(a, "done")).andExpect(status().isAccepted());
  }

  @Test
  void rejectsUntrustedOrUnboundDataWithoutChangingTheInbox() throws Exception {
    Attempt a = start();
    park(a);
    var original = store.events(a.id(), 0, 100);
    String key = a.operation().key(), hash = a.operation().requestHash();
    send(a, Map.of("receiptId", "no-proof")).andExpect(status().isBadRequest());
    send(a, signed(key, hash, "saved", ReviewStoreTest.signingKey()))
        .andExpect(status().isBadRequest());
    send(a, signed(key, "0".repeat(64), "saved", ISSUER)).andExpect(status().isConflict());
    send(a, signed(a.id() + ":Save", hash, "saved", ISSUER)).andExpect(status().isConflict());
    send(a, proof(start(), "another job")).andExpect(status().isConflict());
    assertThat(store.events(a.id(), 0, 100)).isEqualTo(original);
    assertThat(state(a)).isEqualTo("WAITING");
  }

  @Test
  void earlyReceiptIsDurableButDoesNotFinishAnActiveAttempt() throws Exception {
    Attempt a = start();
    Receipt proof = proof(a, "保存完成");
    send(a, proof)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.state").value("RECEIVED"))
        .andExpect(jsonPath("$.duplicate").value(false));
    send(a, proof).andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
    send(a, proof(a, "different")).andExpect(status().isConflict());
    mvc.perform(get("/api/runs/{id}/reviews", a.id()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.deliveries[0].receiptId").value("done-1"))
        .andExpect(jsonPath("$.deliveries[0].response").doesNotExist())
        .andExpect(jsonPath("$.deliveries[0].signature").doesNotExist());
    reviews.consume(a.id(), "save");
    assertThat(store.find(a.id()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
    park(a);
    assertThat(state(a)).isEqualTo("RECEIVED");
    var parked = store.find(a.id()).orElseThrow();
    reviews.consume(a.id(), "save");
    assertThat(state(a)).isEqualTo("APPLIED");
    var resumed = store.find(a.id()).orElseThrow();
    assertThat(resumed.status()).isEqualTo(RunStatus.QUEUED);
    assertThat(resumed.nodes().getFirst().output()).isEqualTo("保存完成");
    assertThat(resumed.nodes().getFirst().attempts())
        .isEqualTo(parked.nodes().getFirst().attempts());
    assertThat(resumed.nodes().getLast().status()).isEqualTo(NodeStatus.PENDING);
    var history = store.events(a.id(), 0, 100);
    reviews.consume(a.id(), "save");
    send(a, proof).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("APPLIED"));
    assertThat(store.events(a.id(), 0, 100)).isEqualTo(history);
    assertThat(history.stream().filter(e -> e.type().equals("RECEIPT_RECEIVED"))).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT receipt_json FROM receipt_inbox WHERE run_id=?", String.class, a.id()))
        .isNull();
  }

  @Test
  void waitingOperationFencesBothLookupsAndResendsUnderTheRunLock() {
    Attempt a = start();
    park(a);
    service.resume(a.id());
    var lease = store.claim(a.id(), "replacement", 15).orElseThrow();
    assertThat(store.begin(lease, "save", "input")).isEqualTo(2);
    for (boolean lookup : new boolean[] {false, true}) {
      assertThatThrownBy(() -> store.operationState(lease, "save", "UNKNOWN", null, lookup))
          .isInstanceOf(ManualReviewException.class);
    }
    assertThat(store.operation(a.id(), "save").orElseThrow().checks()).isZero();
    assertThat(state(a)).isEqualTo("WAITING");
  }

  @Test
  void twoConsumersAndAnOperatorCannotConfirmTheSameNodeTwice() throws Exception {
    var a = start();
    park(a);
    var receipt = proof(a, "saved");
    inbox.receive(a.id(), "save", receipt);
    CyclicBarrier start = new CyclicBarrier(3);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Callable<Void>> work = new ArrayList<>();
      for (int i = 0; i < 2; i++)
        work.add(
            () -> {
              start.await(10, TimeUnit.SECONDS);
              reviews.consume(a.id(), "save");
              return null;
            });
      work.add(
          () -> {
            start.await(10, TimeUnit.SECONDS);
            reviews.confirm(a.id(), "save", new ReviewRequest("desk-A", receipt));
            return null;
          });
      for (var result : pool.invokeAll(work, 20, TimeUnit.SECONDS)) result.get();
    }
    assertThat(state(a)).isIn("APPLIED", "MANUAL");
    var events = store.events(a.id(), 0, 100);
    for (String type : List.of("NODE_SUCCEEDED", "REVIEW_CONFIRMED", "RECEIPT_RECEIVED"))
      assertThat(events.stream().filter(e -> e.type().equals(type))).hasSize(1);
    assertThat(store.find(a.id()).orElseThrow().status()).isEqualTo(RunStatus.QUEUED);
  }

  @Test
  void finalQueueFailureRollsBackReceiptConsumptionAndReplaysOnce() throws Exception {
    var a = start();
    park(a);
    inbox.receive(a.id(), "save", proof(a, "saved"));
    var original = store.events(a.id(), 0, 100);
    jdbc.execute(
        "ALTER TABLE run_event ADD CONSTRAINT fail_callback_commit CHECK (run_id <> '"
            + a.id()
            + "' OR event_type <> 'RUN_QUEUED' OR seq <= "
            + original.getLast().seq()
            + ")");
    try {
      assertThatThrownBy(() -> reviews.consume(a.id(), "save"))
          .isInstanceOf(DataIntegrityViolationException.class);
      assertThat(state(a)).isEqualTo("RECEIVED");
      assertThat(store.events(a.id(), 0, 100)).isEqualTo(original);
      assertThat(store.operation(a.id(), "save").orElseThrow().state()).isEqualTo("UNKNOWN");
    } finally {
      jdbc.execute("ALTER TABLE run_event DROP CONSTRAINT fail_callback_commit");
    }
    reviews.consume(a.id(), "save");
    assertThat(state(a)).isEqualTo("APPLIED");
  }

  @Test
  void synchronousSuccessRetiresAnEquivalentEarlyReceipt() throws Exception {
    var a = start();
    var proof = proof(a, "saved");
    inbox.receive(a.id(), "save", proof);
    store.operationState(a.lease(), "save", "CONFIRMED", "saved", false);
    assertThat(state(a)).isEqualTo("HTTP_CONFIRMED");
    assertThat(inbox.receive(a.id(), "save", proof).duplicate()).isTrue();
    assertThat(reviews.list(a.id()).audit()).isEmpty();
  }

  @Test
  void contradictoryResponseStopsAutomaticDelivery() throws Exception {
    var a = start();
    var proof = proof(a, "confirmed report");
    inbox.receive(a.id(), "save", proof);
    assertThatThrownBy(
            () -> store.operationState(a.lease(), "save", "CONFIRMED", "different", false))
        .isInstanceOf(ManualReviewException.class);
    store.complete(
        a.lease(),
        "save",
        a.number(),
        NodeStatus.MANUAL_REVIEW,
        null,
        "conflicting evidence",
        1,
        0);
    assertThat(store.settle(a.lease())).isTrue();
    reviews.consume(a.id(), "save");
    assertThat(state(a)).isEqualTo("CONFLICT");
    assertThat(store.operation(a.id(), "save").orElseThrow().state()).isEqualTo("UNKNOWN");
    assertThat(reviews.confirm(a.id(), "save", new ReviewRequest("desk", proof(a, "other"))))
        .isEmpty();
    assertThat(reviews.confirm(a.id(), "save", new ReviewRequest("desk", proof))).isPresent();
    assertThat(state(a)).isEqualTo("MANUAL");
  }
}
