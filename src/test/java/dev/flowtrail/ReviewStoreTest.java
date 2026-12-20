package dev.flowtrail;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowtrail.api.*;
import dev.flowtrail.persistence.*;
import dev.flowtrail.runtime.*;
import dev.flowtrail.service.FlowTrailService;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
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
      "spring.datasource.url=jdbc:h2:mem:reviews;DB_CLOSE_DELAY=-1",
      "flowtrail.runtime.enabled=false"
    })
@AutoConfigureMockMvc
class ReviewStoreTest {
  static final KeyPair KEYS = signingKey();
  @Autowired JdbcTemplate jdbc;
  @Autowired RuntimeStore store;
  @Autowired ReviewStore reviews;
  @Autowired FlowTrailService service;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;

  static KeyPair signingKey() {
    try {
      return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException(ex);
    }
  }

  @DynamicPropertySource
  static void trust(DynamicPropertyRegistry props) {
    props.add(
        "flowtrail.review.public-key",
        () -> Base64.getEncoder().encodeToString(KEYS.getPublic().getEncoded()));
  }

  @Test
  void publicKeyAloneDoesNotOptInToAutomaticDelivery() throws Exception {
    String id = stalled(false);
    var request = valid(id, "desk");
    mvc.perform(
            post("/api/runs/{id}/receipts/save", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(request.receipt())))
        .andExpect(status().isServiceUnavailable());
    assertStalled(id);
    assertThat(reviews.list(id).deliveries()).isEmpty();
  }

  @Test
  void missingForgeryWrongHashAndCrossRunReceiptsCannotReleaseSuccessor() throws Exception {
    String id = stalled(false);
    var pending = reviews.list(id).pending().getFirst();
    assertThat(pending.operationKey()).isEqualTo(id + ":save");
    mvc.perform(get("/api/runs/{id}/reviews", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pending[0].requestHash").value(pending.requestHash()))
        .andExpect(jsonPath("$.pending[0].request").doesNotExist());
    submit(id, Map.of("reviewer", "desk")).andExpect(status().isBadRequest());
    submit(id, new ReviewRequest("desk", signed(id, pending.requestHash(), signingKey())))
        .andExpect(status().isBadRequest());
    submit(id, new ReviewRequest("desk", signed(id, "0".repeat(64), KEYS)))
        .andExpect(status().isConflict());
    submit(id, valid(stalled(false), "another-desk")).andExpect(status().isConflict());
    assertThat(reviews.list(id).audit())
        .extracting(ReviewQueue.Entry::type)
        .containsExactly("REVIEW_CONFLICT", "REVIEW_CONFLICT");
    assertStalled(id);
  }

  @Test
  void simultaneousClaimsHaveOneWinnerAndOriginalAttemptRemainsUnchanged() throws Exception {
    String id = stalled(false);
    var before = service.getRun(id).nodes().getFirst().attempts();
    ReviewRequest a = valid(id, "A"), b = valid(id, "B");
    CyclicBarrier start = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Integer>> results =
          List.of(a, b).stream()
              .map(
                  req ->
                      pool.submit(
                          () -> {
                            start.await(10, TimeUnit.SECONDS);
                            return submit(id, req).andReturn().getResponse().getStatus();
                          }))
              .toList();
      assertThat(
              List.of(
                  results.get(0).get(15, TimeUnit.SECONDS),
                  results.get(1).get(15, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(200, 409);
    }
    var ledger = reviews.list(id);
    assertThat(ledger.pending()).isEmpty();
    assertThat(ledger.audit())
        .extracting(ReviewQueue.Entry::type)
        .containsExactly("REVIEW_CONFLICT", "REVIEW_CONFIRMED");
    assertThat(ledger.audit())
        .extracting(e -> e.details().get("reviewer"))
        .containsExactlyInAnyOrder("A", "B");
    assertThat(store.operation(id, "save").orElseThrow().state()).isEqualTo("CONFIRMED");
    var run = service.getRun(id);
    assertThat(run.status()).isEqualTo(RunStatus.QUEUED);
    assertThat(run.finishedAt()).isNull();
    assertThat(run.nodes().getFirst().attempts()).isEqualTo(before);
    assertThat(run.nodes().getFirst().output()).isEqualTo("saved · 月报");
    assertThat(run.nodes().getLast().status()).isEqualTo(NodeStatus.PENDING);
    var lease = store.claim(id, "new-worker", 10).orElseThrow();
    assertThat(store.begin(lease, "save", "input")).isZero();
    assertThat(store.begin(lease, "next", "input")).isOne();
  }

  @Test
  void failureToAppendFinalQueueEventRollsBackOperationNodeAuditAndRun() throws Exception {
    String id = stalled(false);
    var request = valid(id, "desk");
    var history = store.events(id, 0, 100);
    long cursor = history.getLast().seq();
    jdbc.execute(
        "ALTER TABLE run_event ADD CONSTRAINT stop_requeue CHECK (run_id <> '"
            + id
            + "' OR event_type <> 'RUN_QUEUED' OR seq <= "
            + cursor
            + ")");
    try {
      assertThatThrownBy(() -> reviews.confirm(id, "save", request))
          .isInstanceOf(DataIntegrityViolationException.class);
      assertThat(store.events(id, 0, 100)).isEqualTo(history);
      assertThat(reviews.list(id).audit()).isEmpty();
      assertStalled(id);
    } finally {
      jdbc.execute("ALTER TABLE run_event DROP CONSTRAINT stop_requeue");
    }
    submit(id, request).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUEUED"));
    assertThat(reviews.list(id).audit().getFirst().seq()).isEqualTo(cursor + 1);
  }

  @Test
  void evidenceDoesNotRetryAFailedSibling() throws Exception {
    String id = stalled(true);
    submit(id, valid(id, "desk"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("FAILED"));
    assertThat(service.getRun(id).nodes())
        .extracting(NodeResult::status)
        .containsExactly(NodeStatus.SUCCEEDED, NodeStatus.FAILED, NodeStatus.SKIPPED);
    assertThat(store.events(id, 0, 100).getLast().type()).isEqualTo("RUN_FAILED");
  }

  @Test
  void oldestUnresolvedRunsAreVisibleOutsideWorkflowHistory() throws Exception {
    String id = stalled(false);
    mvc.perform(get("/api/reviews/pending"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$[?(@.runId=='" + id + "')].pendingCount")
                .value(org.hamcrest.Matchers.contains(1)));
    submit(id, valid(id, "desk")).andExpect(status().isOk());
    assertThat(reviews.pendingRuns(0)).noneMatch(t -> t.runId().equals(id));
    mvc.perform(get("/api/reviews/pending?offset=-1")).andExpect(status().isBadRequest());
    mvc.perform(get("/api/reviews/pending?offset=50"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$").isEmpty())
        .andExpect(header().doesNotExist("X-Next-Offset"));
  }

  @Test
  void explicitResumeBeforeReviewLeavesRequeuedRunUntouched() throws Exception {
    String id = stalled(false);
    var request = valid(id, "desk");
    service.resume(id);
    submit(id, request).andExpect(status().isConflict());
    assertThat(service.getRun(id).status()).isEqualTo(RunStatus.QUEUED);
    assertThat(store.operation(id, "save").orElseThrow().state()).isEqualTo("UNKNOWN");
    assertThat(reviews.list(id).audit().getFirst().type()).isEqualTo("REVIEW_CONFLICT");
  }

  ResultActions submit(String id, Object body) throws Exception {
    return mvc.perform(
        post("/api/runs/{id}/reviews/save", id)
            .contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsBytes(body)));
  }

  void assertStalled(String id) {
    var run = service.getRun(id);
    assertThat(run.status()).isEqualTo(RunStatus.MANUAL_REVIEW);
    assertThat(run.nodes())
        .extracting(NodeResult::status)
        .containsExactly(NodeStatus.MANUAL_REVIEW, NodeStatus.SKIPPED);
    assertThat(store.operation(id, "save").orElseThrow().state()).isEqualTo("UNKNOWN");
    assertThat(reviews.list(id).pending()).hasSize(1);
  }

  ReviewRequest valid(String id, String label) throws Exception {
    return new ReviewRequest(
        label, signed(id, store.operation(id, "save").orElseThrow().requestHash(), KEYS));
  }

  ReviewRequest.Receipt signed(String id, String hash, KeyPair issuer) throws Exception {
    String key = id + ":save", response = "saved · 月报";
    Signature signer = Signature.getInstance("Ed25519");
    signer.initSign(issuer.getPrivate());
    signer.update(
        ("flowtrail:confirmed:v1\n"
                + key
                + "\n"
                + hash
                + "\nreceipt-1\n"
                + RuntimeStore.digest(response))
            .getBytes(StandardCharsets.UTF_8));
    return new ReviewRequest.Receipt(
        key, hash, "receipt-1", response, Base64.getEncoder().encodeToString(signer.sign()));
  }

  String stalled(boolean sibling) {
    var nodes = new ArrayList<NodeDefinition>();
    String url = "http://127.0.0.1:1/reports";
    nodes.add(
        new NodeDefinition(
            "save", NodeType.HTTP, List.of(), null, url, "POST", Map.of(), "report", 1000));
    if (sibling)
      nodes.add(
          new NodeDefinition(
              "peer", NodeType.TEXT, List.of(), "other", null, null, Map.of(), null, null));
    nodes.add(
        new NodeDefinition(
            "next",
            NodeType.TEXT,
            List.of("save"),
            "${save.output}",
            null,
            null,
            Map.of(),
            null,
            null));
    var workflow = service.createWorkflow(new WorkflowRequest("review", nodes));
    String id = service.executeWorkflow(workflow.id(), new RunRequest(Map.of()), null).id();
    var lease = store.claim(id, "worker", 10).orElseThrow();
    int attempt = store.begin(lease, "save", "input");
    store.prepare(
        lease, "save", new FrozenRequest("POST", url, "report", Map.of(), 1000, null, false));
    store.operationState(lease, "save", "UNKNOWN", null, false);
    if (sibling) {
      int peer = store.begin(lease, "peer", "input");
      store.complete(lease, "peer", peer, NodeStatus.FAILED, null, "peer failed", 1, 0);
    }
    store.complete(lease, "save", attempt, NodeStatus.MANUAL_REVIEW, null, "missing receipt", 1, 0);
    assertThat(store.settle(lease)).isTrue();
    return id;
  }
}
