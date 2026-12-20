package dev.flowtrail;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowtrail.error.GlobalExceptionHandler;
import dev.flowtrail.events.EventController;
import dev.flowtrail.persistence.RuntimeStore;
import java.util.*;
import java.util.stream.LongStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class EventReplayTest {
  private static final String PATH = "/api/runs/{id}/events";

  private static MockMvc mvc(EventController controller) {
    return MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(new GlobalExceptionHandler())
        .build();
  }

  private static RuntimeStore store(DataSource db) {
    return new RuntimeStore(new JdbcTemplate(db), new ObjectMapper().findAndRegisterModules());
  }

  private static EventController createController(RuntimeStore store) {
    return new EventController(store);
  }

  private static String finishedRun(DataSource source, RuntimeStore store, int total) {
    var run = CheckpointLeaseTest.create(source, store);
    var jdbc = new JdbcTemplate(source);
    List<Object[]> args = new ArrayList<>();
    // The real create() above already wrote event 1.
    for (int i = 2; i <= total; i++) {
      args.add(
          new Object[] {
            run.id(),
            i,
            "first",
            2,
            i == total ? "RUN_SUCCEEDED" : "LLM_DELTA",
            "{\"index\":" + i + "}"
          });
    }
    jdbc.batchUpdate(
        "INSERT INTO run_event (run_id,seq,node_id,attempt_id,event_type,payload_json,created_at) VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(6))",
        args);
    jdbc.update(
        "UPDATE workflow_run SET status='SUCCEEDED',event_seq=? WHERE id=?", total, run.id());
    return run.id();
  }

  private static List<Long> replay(MockMvc api, String id, long after, String last)
      throws Exception {
    var request = get(PATH, id).param("after", Long.toString(after));
    if (last != null) request.header("Last-Event-ID", last);
    var result = api.perform(request).andExpect(request().asyncStarted()).andReturn();
    result.getAsyncResult(4000);
    String body =
        api.perform(asyncDispatch(result))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return body.lines()
        .filter(line -> line.startsWith("id:"))
        .map(line -> Long.valueOf(line.substring(3).strip()))
        .toList();
  }

  @Test
  void historyAndThreePagesReadEventsWithoutMaterializingRunDetails() throws Exception {
    verifyReads(CheckpointLeaseTest.h2());
  }

  static void verifyReads(DataSource source) throws Exception {
    var trace = new RuntimeDispatchTest.ReadTrace(source);
    var store = store(trace);
    String id = finishedRun(source, store, 205);
    var controller = createController(store);
    try {
      var api = mvc(controller);
      trace.reset();
      api.perform(get(PATH + "/history", id).param("after", "203"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(2))
          .andExpect(jsonPath("$[0].seq").value(204))
          .andExpect(jsonPath("$[0].nodeId").value("first"))
          .andExpect(jsonPath("$[0].attemptId").value(2))
          .andExpect(jsonPath("$[1].payload.index").value(205))
          .andExpect(jsonPath("$[1].type").value("RUN_SUCCEEDED"));
      int history = trace.queries;
      int expansions = trace.historyQueries;
      trace.reset();
      assertThat(replay(api, id, 0, null))
          .containsExactlyElementsOf(LongStream.rangeClosed(1, 205).boxed().toList());
      int reads = trace.queries;
      expansions += trace.historyQueries;
      trace.reset();
      assertThat(replay(api, id, 1, "203")).containsExactly(204L, 205L);
      int resume = trace.queries;
      expansions += trace.historyQueries;
      trace.reset();
      assertThat(replay(api, id, 205, "102")).isEmpty();
      int empty = trace.queries;
      expansions += trace.historyQueries;
      System.out.printf(
          "Replay SELECT counts: history=%d, all=%d, resume=%d, caughtUp=%d, attempts=%d%n",
          history, reads, resume, empty, expansions);
      assertThat(List.of(history, reads, resume, empty, expansions)).containsExactly(1, 3, 1, 1, 0);
    } finally {
      controller.close();
    }
  }

  @Test
  void negativeOrMalformedCursorsDoNotHideBehindAValidOne() throws Exception {
    var dataSource = CheckpointLeaseTest.h2();
    var store = store(dataSource);
    String id = finishedRun(dataSource, store, 3);
    var controller = createController(store);
    try {
      var api = mvc(controller);
      for (String last : List.of("-1", "x", "9223372036854775808")) {
        api.perform(get(PATH, id).param("after", "1").header("Last-Event-ID", last))
            .andExpect(status().isBadRequest());
      }
      api.perform(get(PATH, id).param("after", "-1").header("Last-Event-ID", "2"))
          .andExpect(status().isBadRequest());
      api.perform(get(PATH + "/history", id).param("after", "-1"))
          .andExpect(status().isBadRequest());
      api.perform(get(PATH + "/history", "unknown")).andExpect(status().isNotFound());
      // Even one leaked permit per failed first read would now exhaust admission.
      for (int i = 0; i < 41; i++) {
        api.perform(get(PATH, "unknown")).andExpect(status().isNotFound());
      }
      assertThat(replay(api, id, 2, "1")).containsExactly(3L);
    } finally {
      controller.close();
    }
  }

  @Test
  void eventSourceClientsGetTheOriginalErrorBeforeTheStreamStarts() throws Exception {
    var source = CheckpointLeaseTest.h2();
    var store = store(source);
    var controller = createController(store);
    try {
      var api = mvc(controller);
      api.perform(get(PATH, "unknown").accept("text/event-stream"))
          .andExpect(status().isNotFound())
          .andExpect(content().contentTypeCompatibleWith("application/json"))
          .andExpect(jsonPath("$.code").value("NOT_FOUND"));
      for (String after : List.of("-1", "broken", "9223372036854775808")) {
        api.perform(get(PATH, "unknown").accept("text/event-stream").param("after", after))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        api.perform(get(PATH + "/history", "unknown").param("after", after))
            .andExpect(status().isBadRequest());
      }
    } finally {
      controller.close();
    }
  }

  @Test
  void exactPageBoundaryNeedsNoEmptyReadAndHistoryHasItsOwnLimit() throws Exception {
    var dataSource = CheckpointLeaseTest.h2();
    var trace = new RuntimeDispatchTest.ReadTrace(dataSource);
    var store = store(trace);
    String id = finishedRun(dataSource, store, 1001);
    var controller = createController(store);
    try {
      var api = mvc(controller);
      api.perform(get(PATH + "/history", id))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(1000))
          .andExpect(jsonPath("$[999].seq").value(1000));
      api.perform(get(PATH + "/history", id).param("after", "1000"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(1))
          .andExpect(jsonPath("$[0].seq").value(1001));
      trace.reset();
      assertThat(replay(api, id, 801, null))
          .containsExactlyElementsOf(LongStream.rangeClosed(802, 1001).boxed().toList());
      assertThat(trace.queries).isEqualTo(2);
    } finally {
      controller.close();
    }
  }

  @Test
  void eightIdleSubscriptionsDoNotPreventAnotherRunFromReplaying() throws Exception {
    var dataSource = CheckpointLeaseTest.h2();
    var store = store(dataSource);
    String waiting = CheckpointLeaseTest.create(dataSource, store).id();
    String finished = finishedRun(dataSource, store, 3);
    var controller = createController(store);
    try {
      var api = mvc(controller);
      for (int i = 0; i < 8; i++) {
        api.perform(get(PATH, waiting).param("after", "1")).andExpect(request().asyncStarted());
      }
      assertThat(replay(api, finished, 1, null)).containsExactly(2L, 3L);
    } finally {
      controller.close();
    }
  }
}
