package dev.flowtrail.api;

import dev.flowtrail.error.ApiException;
import dev.flowtrail.persistence.ReviewStore;
import dev.flowtrail.persistence.RuntimeStore;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ReviewController {
  private final ReviewStore reviews;

  public ReviewController(ReviewStore reviews) {
    this.reviews = reviews;
  }

  @GetMapping("/reviews/pending")
  public ResponseEntity<List<ReviewQueue.Task>> pending(
      @RequestParam(defaultValue = "0") String offset) {
    if (!offset.matches("[0-9]{1,9}"))
      throw ApiException.validation("Invalid pending review offset");
    int start = Integer.parseInt(offset);
    var tasks = reviews.pendingRuns(start);
    var response = ResponseEntity.ok();
    if (tasks.size() > 50) response.header("X-Next-Offset", Integer.toString(start + 50));
    return response.body(tasks.subList(0, Math.min(50, tasks.size())));
  }

  @GetMapping("/runs/{runId}/reviews")
  public ReviewQueue list(@PathVariable String runId) {
    return reviews.list(runId);
  }

  @PostMapping("/runs/{runId}/reviews/{nodeId}")
  public Run confirm(
      @PathVariable String runId,
      @PathVariable String nodeId,
      @RequestBody @Valid ReviewRequest request) {
    // Return 409 after the losing review's audit entry has committed.
    return reviews
        .confirm(runId, nodeId, request)
        .orElseThrow(
            () ->
                RuntimeStore.conflict("Receipt does not match a pending write. Refresh reviews."));
  }
}
