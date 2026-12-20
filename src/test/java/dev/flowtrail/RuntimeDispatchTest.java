package dev.flowtrail;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowtrail.api.*;
import dev.flowtrail.execution.NodeExecutorRegistry;
import dev.flowtrail.execution.ReferenceResolver;
import dev.flowtrail.execution.TextNodeExecutor;
import dev.flowtrail.persistence.FlowTrailRepository;
import dev.flowtrail.persistence.RuntimeStore;
import dev.flowtrail.runtime.Lease;
import dev.flowtrail.runtime.RunCoordinator;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

class RuntimeDispatchTest {
  private static Workflow workflow(DataSource source, int size) {
    List<NodeDefinition> nodes =
        IntStream.range(0, size)
            .mapToObj(
                i ->
                    new NodeDefinition(
                        "step" + i,
                        NodeType.TEXT,
                        List.of(),
                        "item" + i,
                        null,
                        null,
                        Map.of(),
                        null,
                        null))
            .toList();
    var workflow = new Workflow(UUID.randomUUID().toString(), "dispatch", nodes, Instant.now());
    new FlowTrailRepository(new JdbcTemplate(source), new ObjectMapper().findAndRegisterModules())
        .saveWorkflow(workflow);
    return workflow;
  }

  @Test
  void oneSlotDoesNotDispatchTheWaitingRetryAheadOfReadyWork() throws Exception {
    var db = CheckpointLeaseTest.h2();
    var jdbc = new JdbcTemplate(db);
    var starts = new LinkedBlockingQueue<String>();
    RuntimeStore store =
        new RuntimeStore(jdbc, new ObjectMapper().findAndRegisterModules()) {
          @Override
          public int begin(Lease lease, String nodeId, String hash) {
            starts.add(nodeId);
            return super.begin(lease, nodeId, hash);
          }
        };
    Workflow workflow = workflow(db, 2);
    Run run = store.create(workflow, workflow.nodes(), Map.of(), null, Map.of());
    jdbc.update(
        "UPDATE node_run SET ready_at=? WHERE run_id=? AND node_id='step0'",
        Timestamp.from(Instant.now().plusSeconds(3600)),
        run.id());
    var executors =
        new NodeExecutorRegistry(List.of(new TextNodeExecutor(new ReferenceResolver())));
    var coordinator = new RunCoordinator(store, executors, 1, 1, 1, 15, "100,300", true);
    try {
      coordinator.start();
      assertThat(starts.poll(10, TimeUnit.SECONDS)).isEqualTo("step1");
      jdbc.update(
          "UPDATE node_run SET ready_at=CURRENT_TIMESTAMP(6) WHERE run_id=? AND node_id='step0'",
          run.id());
      assertThat(starts.poll(10, TimeUnit.SECONDS)).isEqualTo("step0");
      org.awaitility.Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .untilAsserted(
              () ->
                  assertThat(store.find(run.id()).orElseThrow().status())
                      .isEqualTo(RunStatus.SUCCEEDED));
      assertThat(starts).isEmpty();
      assertThat(store.find(run.id()).orElseThrow().nodes())
          .allSatisfy(n -> assertThat(n.attempts()).hasSize(1));
    } finally {
      coordinator.stop();
    }
  }

  @Test
  void h2ReadsUseBoundedQueriesAndNeverHoldAConnectionInsideAnotherRead() {
    verifyReads(CheckpointLeaseTest.h2());
  }

  @Test
  void fiftyRunsFitOneConnectionAndKeepTheLatestPageInOrder() {
    var config = new com.zaxxer.hikari.HikariConfig();
    config.setDataSource(CheckpointLeaseTest.h2());
    config.setMaximumPoolSize(1);
    config.setConnectionTimeout(2000);
    try (var pool = new com.zaxxer.hikari.HikariDataSource(config)) {
      var trace = new ReadTrace(pool);
      var jdbc = new JdbcTemplate(trace);
      var store = new RuntimeStore(jdbc, new ObjectMapper().findAndRegisterModules());
      var wf = workflow(pool, 30);
      List<String> expected = new ArrayList<>();
      for (int i = 0; i < 51; i++) {
        Run run = store.create(wf, wf.nodes(), Map.of("tag", "r" + i), null, Map.of());
        jdbc.update(
            "UPDATE workflow_run SET started_at=? WHERE id=?",
            Timestamp.from(Instant.ofEpochSecond(1700000000L + i)),
            run.id());
        expected.addFirst(run.id());
      }
      trace.reset();
      var page = store.list(wf.id());
      assertThat(page).extracting(Run::id).containsExactlyElementsOf(expected.subList(0, 50));
      assertThat(page).allSatisfy(run -> assertThat(run.nodes()).hasSize(30));
      assertThat(trace.queries).isEqualTo(3);
      assertThat(trace.peak).isOne();
      assertThat(trace.open).isZero();
    }
  }

  static void verifyReads(DataSource source) {
    var trace = new ReadTrace(source);
    RuntimeStore store =
        new RuntimeStore(new JdbcTemplate(trace), new ObjectMapper().findAndRegisterModules());
    var measurements = new ArrayList<Counts>();
    for (int size : List.of(1, 6, 30)) {
      Workflow workflow = workflow(source, size);
      for (int k = 0; k < 3; k++) {
        String tag = "run" + k;
        Run run = store.create(workflow, workflow.nodes(), Map.of("tag", tag), null, Map.of());
        Lease lease = store.claim(run.id(), tag, 300).orElseThrow();
        int first = store.begin(lease, "step0", "hash");
        store.complete(lease, "step0", first, NodeStatus.PENDING, null, "retry-" + tag, 5, 0);
        int second = store.begin(lease, "step0", "hash");
        store.complete(lease, "step0", second, NodeStatus.SUCCEEDED, "answer-" + tag, null, 7, 0);
      }
      List<Run> expected = store.list(workflow.id());
      assertThat(expected).hasSize(3);
      for (Run r : expected) {
        String tag = r.inputs().get("tag");
        assertThat(r.nodes())
            .extracting(NodeResult::id)
            .containsExactlyElementsOf(workflow.nodes().stream().map(NodeDefinition::id).toList());
        assertThat(r.nodes().getFirst().attempts())
            .extracting(NodeAttempt::status)
            .containsExactly("FAILED", "SUCCEEDED");
        assertThat(r.nodes().getFirst().attempts().getFirst().error()).isEqualTo("retry-" + tag);
        assertThat(r.nodes().getFirst().attempts().getLast().output()).isEqualTo("answer-" + tag);
        assertThat(r.nodes().stream().skip(1)).allMatch(n -> n.attempts().isEmpty());
      }
      Run saved = expected.getFirst();
      trace.reset();
      store.snapshot(saved.id());
      int scheduling = trace.queries;
      int history = trace.historyQueries;
      int maxConnections = trace.peak;
      trace.reset();
      assertThat(store.find(saved.id())).contains(saved);
      int detail = trace.queries;
      maxConnections = Math.max(maxConnections, trace.peak);
      trace.reset();
      assertThat(store.list(workflow.id())).containsExactlyElementsOf(expected);
      maxConnections = Math.max(maxConnections, trace.peak);
      measurements.add(
          new Counts(size, scheduling, history, detail, trace.queries, maxConnections));
      trace.reset();
      assertThat(store.list(UUID.randomUUID().toString())).isEmpty();
      assertThat(trace.queries).isOne();
      trace.reset();
      assertThat(store.find(UUID.randomUUID().toString())).isEmpty();
      assertThat(trace.queries).isOne();
    }
    System.out.println("Runtime read counts " + measurements);
    assertAll(
        measurements.stream()
            .map(m -> () -> assertThat(m).isEqualTo(new Counts(m.nodes(), 2, 0, 3, 3, 1))));
  }

  private record Counts(
      int nodes, int schedule, int history, int detail, int list, int peakConnections) {}

  /** Count actual JDBC SELECT preparations without requiring a database query log. */
  private static class ReadTrace extends DelegatingDataSource {
    int queries, historyQueries, open, peak;

    ReadTrace(DataSource source) {
      super(source);
    }

    void reset() {
      assertThat(open).isZero();
      queries = historyQueries = peak = 0;
    }

    @Override
    public Connection getConnection() throws SQLException {
      Connection connection = super.getConnection();
      peak = Math.max(peak, ++open);
      return (Connection)
          Proxy.newProxyInstance(
              getClass().getClassLoader(),
              new Class<?>[] {Connection.class},
              (proxy, method, args) -> {
                if (method.getName().equals("prepareStatement")
                    && args[0] instanceof String sql
                    && sql.stripLeading().toUpperCase(Locale.ROOT).startsWith("SELECT")) {
                  queries++;
                  if (sql.toLowerCase(Locale.ROOT).contains("node_attempt")) historyQueries++;
                }
                if (method.getName().equals("close")) open--;
                try {
                  return method.invoke(connection, args);
                } catch (InvocationTargetException failure) {
                  throw failure.getCause();
                }
              });
    }
  }
}
