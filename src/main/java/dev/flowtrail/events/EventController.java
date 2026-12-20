package dev.flowtrail.events;

import dev.flowtrail.error.ApiException;
import dev.flowtrail.persistence.RuntimeStore;
import dev.flowtrail.persistence.RuntimeStore.EventPage;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/runs")
public class EventController {
  private static final int PAGE_SIZE = 100;
  private static final long HEARTBEAT_NANOS = TimeUnit.SECONDS.toNanos(2);
  // Preserve the previous admission bound (8 workers + 32 pending) without a waiting stream queue.
  private final Semaphore slots = new Semaphore(40);
  private final ExecutorService streams =
      Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("flowtrail-sse-", 0).factory());
  private final RuntimeStore store;

  public EventController(RuntimeStore store) {
    this.store = store;
  }

  @GetMapping("/{id}/events/history")
  public List<RunEvent> history(
      @PathVariable String id, @RequestParam(defaultValue = "0") long after) {
    validateCursor(after);
    return store.eventPage(id, after, 1000).events();
  }

  @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter stream(
      @PathVariable String id,
      @RequestParam(defaultValue = "0") long after,
      @RequestHeader(value = "Last-Event-ID", required = false) String last) {
    long initial = resumeCursor(after, last);
    if (!slots.tryAcquire()) throw capacity();
    boolean accepted = false;
    try {
      // Validate existence and prime the first page before committing an HTTP 200 response.
      EventPage first = store.eventPage(id, initial, PAGE_SIZE);
      SseEmitter emitter = new SseEmitter(30000L);
      AtomicBoolean closed = new AtomicBoolean();
      emitter.onCompletion(() -> closed.set(true));
      emitter.onTimeout(() -> closed.set(true));
      emitter.onError(ex -> closed.set(true));
      streams.execute(
          () -> {
            try {
              deliver(id, initial, first, emitter, closed);
            } finally {
              slots.release();
            }
          });
      accepted = true;
      return emitter;
    } catch (RejectedExecutionException ex) {
      throw capacity();
    } finally {
      if (!accepted) slots.release();
    }
  }

  private void deliver(
      String id, long cursor, EventPage page, SseEmitter emitter, AtomicBoolean closed) {
    long started = System.nanoTime();
    long lastWrite = started;
    try {
      // Flush the headers for caught-up listeners. Comments carry neither a replay ID nor data.
      if (!closed.get() && page.events().isEmpty() && !page.status().terminal()) {
        emitter.send(SseEmitter.event().comment("connected"));
      }
      while (!closed.get() && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(28)) {
        for (RunEvent event : page.events()) {
          if (closed.get()) return;
          emitter.send(
              SseEmitter.event().id(Long.toString(event.seq())).name("workflow").data(event));
          cursor = event.seq();
          lastWrite = System.nanoTime();
        }
        if (closed.get() || (page.status().terminal() && cursor >= page.latestSequence())) break;
        if (System.nanoTime() - lastWrite >= HEARTBEAT_NANOS) {
          emitter.send(SseEmitter.event().comment("keep-alive"));
          lastWrite = System.nanoTime();
        }
        if (page.events().isEmpty() || cursor >= page.latestSequence()) Thread.sleep(100);
        if (closed.get()) return;
        page = store.eventPage(id, cursor, PAGE_SIZE);
      }
      if (!closed.get()) emitter.complete();
    } catch (IOException clientDisconnected) {
      // The servlet container dispatches the send failure. A second completion races that dispatch.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      if (!closed.get()) emitter.complete();
    } catch (RuntimeException ex) {
      if (!closed.get()) emitter.completeWithError(ex);
    }
  }

  private static long resumeCursor(long after, String last) {
    validateCursor(after);
    if (last == null || last.isBlank()) return after;
    try {
      long header = Long.parseLong(last);
      validateCursor(header);
      return Math.max(after, header);
    } catch (NumberFormatException ex) {
      throw ApiException.validation("Invalid Last-Event-ID");
    }
  }

  private static void validateCursor(long cursor) {
    if (cursor < 0) throw ApiException.validation("Event cursor must be nonnegative");
  }

  private static ApiException capacity() {
    return new ApiException(
        HttpStatus.TOO_MANY_REQUESTS, "SSE_CAPACITY", "SSE connection capacity reached");
  }

  @PreDestroy
  public void close() {
    streams.shutdownNow();
  }
}
