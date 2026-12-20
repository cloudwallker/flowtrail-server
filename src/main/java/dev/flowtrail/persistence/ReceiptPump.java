package dev.flowtrail.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** No network I/O, worker slot or open transaction while the provider is still running. */
@Component
@EnableScheduling
@ConditionalOnProperty(
    name = {"flowtrail.receipts.enabled", "flowtrail.runtime.enabled"},
    havingValue = "true",
    matchIfMissing = true)
class ReceiptPump {
  private static final Logger LOG = LoggerFactory.getLogger(ReceiptPump.class);
  private final ReceiptInbox inbox;
  private final ReviewStore reviews;

  ReceiptPump(ReceiptInbox inbox, ReviewStore reviews) {
    this.inbox = inbox;
    this.reviews = reviews;
  }

  @Scheduled(fixedDelay = 500)
  void deliver() {
    for (var c : inbox.ready()) {
      try {
        reviews.consume(c.runId(), c.nodeId());
      } catch (RuntimeException ex) {
        LOG.warn("Receipt delivery deferred ({})", ex.getClass().getSimpleName());
      }
    }
  }
}
