package gg.xp;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import oracle.nosql.driver.util.SimpleRateLimiter;
import oracle.nosql.driver.values.MapValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@Singleton
@Requires(property = "oracle-nosql-secondary.endpoint")
public class Transfer {
	private static final Logger log = LoggerFactory.getLogger(Transfer.class);

	private final OracleNoSqlDb secondary;
	private final OracleNoSqlDb primary;

	public Transfer(@Named("secondary") OracleNoSqlDb secondary, @Named("primary") OracleNoSqlDb primary) {
		this.secondary = secondary;
		this.primary = primary;
	}

	private void doTransfer() {
		SimpleRateLimiter sourceReadRateLimiter = secondary.createReadRateLimiter();
		SimpleRateLimiter targetWriteRateLimiter = primary.createTransferWriteRateLimiter();
		AtomicInteger counter = new AtomicInteger();

		secondary.iterateAll((MapValue row) -> {
			UUID uuid = UUID.fromString(row.get("linkuuid").getString());
			OracleNoSqlDb.TransferEntry entry = secondary.getTransferEntry(uuid, sourceReadRateLimiter);
			if (entry == null) {
				log.warn("Skipping {} because it disappeared from the secondary database during transfer", uuid);
				return;
			}
			primary.putTransferEntry(entry.value(), entry.timestamp(), targetWriteRateLimiter);
			int count = counter.incrementAndGet();
			if (count % 100 == 0) {
				log.info("{} entries transferred", count);
			}
		}, sourceReadRateLimiter);

		log.info("Transfer completed. Total entries transferred: {}", counter.get());
	}

	static void main(String[] args) {
		log.info("Transfer starting");
		try (ApplicationContext context = ApplicationContext.run()) {
			context.getBean(Transfer.class).doTransfer();
			log.info("Transfer complete");
		}
		catch (Throwable t) {
			log.error("Transfer failure", t);
			System.exit(1);
		}
	}
}
