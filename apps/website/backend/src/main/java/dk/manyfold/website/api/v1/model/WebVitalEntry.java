package dk.manyfold.website.api.v1.model;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Single Web Vital metric entry from the frontend.
 *
 * <p>
 * {@code value} and {@code delta} are milliseconds or, for CLS, a score. Their
 * limit is one day in milliseconds, which is more than any page reports.
 */
public record WebVitalEntry(
		@NotBlank @Pattern(regexp = "^(CLS|INP|LCP|FCP|TTFB)$") String name,
		@NotNull @DecimalMin("-86400000") @DecimalMax("86400000") Double value,
		@NotBlank @Pattern(regexp = "^(good|needs-improvement|poor)$") String rating,
		@NotNull @DecimalMin("-86400000") @DecimalMax("86400000") Double delta,
		@NotBlank @Size(max = 64) String id,
		@Size(max = 32) String navigationType,
		@NotBlank @Size(max = 256) String route,
		@NotNull @Positive Long timestamp) {
}
