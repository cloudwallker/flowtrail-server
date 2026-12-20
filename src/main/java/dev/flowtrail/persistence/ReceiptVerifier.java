package dev.flowtrail.persistence;

import dev.flowtrail.api.ReviewRequest.Receipt;
import dev.flowtrail.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Only the trusted downstream holds the private key. Never derive trust from the submitted receipt.
 */
@Component
final class ReceiptVerifier {
  private final PublicKey key;
  private final String fingerprint;

  ReceiptVerifier(@Value("${flowtrail.review.public-key:}") String encoded) {
    if (encoded.isBlank()) {
      this.key = null;
      this.fingerprint = null;
      return;
    }
    try {
      key =
          KeyFactory.getInstance("Ed25519")
              .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encoded.strip())));
      fingerprint = RuntimeStore.digest(Base64.getEncoder().encodeToString(key.getEncoded()));
    } catch (GeneralSecurityException | IllegalArgumentException ex) {
      throw new IllegalArgumentException("Expected a Base64 X.509 Ed25519 review public key");
    }
  }

  boolean enabled() {
    return key != null;
  }

  String fingerprint() {
    return fingerprint;
  }

  String verify(Receipt receipt) {
    if (!enabled())
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "REVIEW_DISABLED", "No trusted receipt key configured");
    if (!StandardCharsets.UTF_8.newEncoder().canEncode(receipt.response())
        || receipt.response().getBytes(StandardCharsets.UTF_8).length > 256 * 1024)
      throw ApiException.validation("Receipt response must be valid UTF-8 within 256 KiB");
    // Operation key, request hash and receipt ID are restricted to ASCII without line breaks.
    String message =
        String.join(
            "\n",
            "flowtrail:confirmed:v1",
            receipt.operationKey(),
            receipt.requestHash(),
            receipt.receiptId(),
            RuntimeStore.digest(receipt.response()));
    try {
      Signature verifier = Signature.getInstance("Ed25519");
      verifier.initVerify(key);
      verifier.update(message.getBytes(StandardCharsets.UTF_8));
      if (verifier.verify(Base64.getDecoder().decode(receipt.signature()))) return fingerprint;
    } catch (GeneralSecurityException | IllegalArgumentException invalid) {
      // Do not echo untrusted signatures or payloads in the API error.
    }
    throw ApiException.validation("Invalid downstream receipt signature");
  }
}
