package dev.flowtrail.api;

import dev.flowtrail.error.ApiException;
import dev.flowtrail.service.FlowTrailService;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class FlowTrailController {
  private final FlowTrailService service;

  public FlowTrailController(FlowTrailService service) {
    this.service = service;
  }

  @GetMapping("/health")
  public Map<String, String> health() {
    return Map.of("status", "UP", "service", "flowtrail-server");
  }

  @PostMapping("/workflows")
  public ResponseEntity<Workflow> createWorkflow(@RequestBody WorkflowRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED).body(service.createWorkflow(request));
  }

  @GetMapping("/workflows")
  public List<Workflow> listWorkflows(
      @RequestParam(defaultValue = "") String name,
      @RequestParam(defaultValue = "") String nodeTypes) {
    String query = name.strip().toLowerCase(Locale.ROOT);
    var required = EnumSet.noneOf(NodeType.class);
    if (!nodeTypes.isBlank()) {
      for (String type : nodeTypes.split(",", -1)) {
        try {
          required.add(NodeType.valueOf(type.strip().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException invalid) {
          throw ApiException.validation("nodeTypes must contain TEXT, HTTP or LLM");
        }
      }
    }
    var workflows = service.listWorkflows();
    if (query.isEmpty() && required.isEmpty()) return workflows;
    return workflows.stream()
        .filter(workflow -> workflow.name().toLowerCase(Locale.ROOT).contains(query))
        .filter(
            workflow -> {
              if (required.isEmpty()) return true;
              var present = EnumSet.noneOf(NodeType.class);
              workflow.nodes().forEach(node -> present.add(node.type()));
              return present.containsAll(required);
            })
        .toList();
  }

  @GetMapping("/workflows/{id}")
  public Workflow getWorkflow(@PathVariable String id) {
    return service.getWorkflow(id);
  }

  @PostMapping("/workflows/validate")
  public ValidationResponse validateWorkflow(@RequestBody WorkflowRequest request) {
    return service.validateWorkflow(request);
  }

  @PostMapping("/workflows/{id}/runs")
  public ResponseEntity<Run> executeWorkflow(
      @PathVariable String id,
      @RequestBody(required = false) RunRequest request,
      @RequestHeader(value = "Idempotency-Key", required = false) String key) {
    Run run = service.executeWorkflow(id, request, key);
    return ResponseEntity.accepted().header("Location", "/api/runs/" + run.id()).body(run);
  }

  @PostMapping("/runs/{id}/resume")
  public ResponseEntity<Run> resume(@PathVariable String id) {
    return ResponseEntity.accepted().body(service.resume(id));
  }

  @GetMapping("/runs/{id}")
  public Run getRun(@PathVariable String id) {
    return service.getRun(id);
  }

  @GetMapping("/workflows/{id}/runs")
  public List<Run> listRuns(@PathVariable String id) {
    return service.listRuns(id);
  }
}
