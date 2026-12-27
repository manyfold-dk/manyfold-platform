package dk.manyfold.accounting.integrations.dinero;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dk.manyfold.accounting.integrations.GuardrailException;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The setting that holds the highest amounts, and what the purchase role may do without it. */
class PurchaseLimitsTest {

  @Test
  void readsOneLimitPerCurrency() {
    assertEquals(
        Map.of("DKK", new BigDecimal("1000"), "EUR", new BigDecimal("100.50")),
        PurchaseLimits.parse("DKK=1000, EUR=100.50").byCurrency());
  }

  @Test
  void aMalformedSettingIsRefused() {
    for (String malformed :
        List.of(
            "1000",
            "DKK",
            "DKK=",
            "DKK=-1",
            "DKK=1.000,00",
            "dkk=1000",
            "DKK=1000,",
            "DKK=1000;EUR=100",
            "DKK=1000,DKK=9000",
            "DKK=1e9")) {
      assertThrows(
          IllegalArgumentException.class, () -> PurchaseLimits.parse(malformed), malformed);
    }
  }

  /** The service reads its settings at the start, so a malformed one stops it there. */
  @Test
  void theServiceStartsWithABlankSettingAndNotWithAMalformedOne() {
    assertEquals(Optional.empty(), configured("").maxTotals());
    assertEquals(
        Optional.of(new PurchaseLimits(Map.of("DKK", new BigDecimal("1000")))),
        configured("DKK=1000").maxTotals());
    assertThrows(RuntimeException.class, () -> configured("1000"));
  }

  private static PurchaseBookerConfig configured(String value) {
    return new SmallRyeConfigBuilder()
        .withMapping(PurchaseBookerConfig.class)
        .withDefaultValue("accounting.purchase-booker.max-totals", value)
        .build()
        .getConfigMapping(PurchaseBookerConfig.class);
  }

  @Test
  void withoutASettingNoPurchaseIsWithinALimit() throws Exception {
    PurchaseBooker unset = new PurchaseBooker(null, Optional::empty);
    JsonNode body =
        new ObjectMapper()
            .readTree(
                "{\"PurchaseType\":\"credit\",\"FileGuid\":\"f\",\"Lines\":[{\"Amount\":1}]}");

    GuardrailException refused =
        assertThrows(GuardrailException.class, () -> unset.checkRequest(body, BigDecimal.ONE));

    assertEquals(403, refused.getResponse().getStatus());
  }
}
