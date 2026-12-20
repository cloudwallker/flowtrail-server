package dev.flowtrail.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record ReviewQueue(
    boolean enabled,
    List<Pending> pending,
    List<Entry> audit,
    boolean inboxEnabled,
    List<Delivery> deliveries) {
  public record Delivery(String nodeId, String state, String receiptId, Instant updatedAt) {}

  public record Task(String runId, String workflowName, Instant waitingSince, int pendingCount) {}

  public record Pending(String nodeId, int attemptId, String operationKey, String requestHash) {}

  public record Entry(
      long seq, String nodeId, String type, Instant createdAt, Map<String, Object> details) {}
}
