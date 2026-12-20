package dev.flowtrail.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** The reviewer label is local audit context, not an authenticated identity. */
public record ReviewRequest(
    @NotNull @Pattern(regexp = "[\\p{L}\\p{N}._-]{1,48}") String reviewer,
    @NotNull @Valid Receipt receipt) {

  public record Receipt(
      @NotNull @Pattern(regexp = "[a-f0-9-]{36}:[A-Za-z][A-Za-z0-9_]{0,39}") String operationKey,
      @NotNull @Pattern(regexp = "[a-f0-9]{64}") String requestHash,
      @NotNull @Pattern(regexp = "[A-Za-z0-9._:-]{1,100}") String receiptId,
      @NotNull @Size(max = 262144) String response,
      @NotNull @Size(max = 100) String signature) {}
}
