package dk.manyfold.accounting.integrations.dinero;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;

/**
 * What a purchase must satisfy besides its expected total, by the role of the caller. {@link
 * DineroWriter} asks at each point; a refusal is a {@link
 * dk.manyfold.accounting.integrations.GuardrailException}.
 */
public interface PurchaseRules {

  /** The rules of a caller with the {@code integration-writer} role: none. */
  PurchaseRules NONE =
      new PurchaseRules() {
        @Override
        public void checkRequest(JsonNode body, BigDecimal expectedTotal) {
          // no rule
        }

        @Override
        public void checkOwner(String voucherGuid) {
          // no rule
        }

        @Override
        public void checkDraft(JsonNode draft, BigDecimal total) {
          // no rule
        }
      };

  /** Before a draft is created: the body the caller sends. */
  void checkRequest(JsonNode body, BigDecimal expectedTotal);

  /** Before a booking, and before anything is read: who made the draft. */
  void checkOwner(String voucherGuid);

  /** The live draft at Dinero, read back after its creation and again before its booking. */
  void checkDraft(JsonNode draft, BigDecimal total);
}
