package dev.flowtrail.runtime;

import dev.flowtrail.api.NodeDefinition;
import dev.flowtrail.api.NodeStatus;
import dev.flowtrail.execution.ModelSnapshot;
import java.util.List;
import java.util.Map;

/**
 * Internal scheduling view. Retry eligibility is advisory; begin() checks again under the lease.
 */
public record RunSnapshot(
    String runId,
    Map<String, String> inputs,
    List<NodeDefinition> definitions,
    Map<String, ModelSnapshot> models,
    Map<String, Node> nodes) {
  public record Node(NodeStatus status, String output, boolean due) {
    public boolean ready() {
      return status == NodeStatus.PENDING && due;
    }
  }
}
