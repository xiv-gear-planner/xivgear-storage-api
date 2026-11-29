package gg.xp;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.core.bind.annotation.Bindable;

@ConfigurationProperties("gear-planner.bulk-transfer")
public record BulkTransferConfig(
		@Bindable(defaultValue = "10.0") double readRatePercent,
		@Bindable(defaultValue = "75.0") double writeRatePercent,
		@Bindable(defaultValue = "600000") int requestTimeoutMs,
		@Bindable(defaultValue = "false") boolean overwriteExistingEntries) {

	public BulkTransferConfig {
		if (!Double.isFinite(readRatePercent) || readRatePercent <= 0.0 || readRatePercent > 100.0) {
			throw new IllegalArgumentException("gear-planner.bulk-transfer.read-rate-percent must be between 0 and 100");
		}
		if (!Double.isFinite(writeRatePercent) || writeRatePercent <= 0.0 || writeRatePercent > 100.0) {
			throw new IllegalArgumentException("gear-planner.bulk-transfer.write-rate-percent must be between 0 and 100");
		}
		if (requestTimeoutMs <= 0) {
			throw new IllegalArgumentException("gear-planner.bulk-transfer.request-timeout-ms must be positive");
		}
	}
}
