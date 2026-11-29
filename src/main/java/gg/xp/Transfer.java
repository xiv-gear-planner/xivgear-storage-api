package gg.xp;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import oracle.nosql.driver.util.SimpleRateLimiter;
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
		AtomicInteger existingEntries = new AtomicInteger();

		secondary.iterateAll((String linkuuid) -> {
			UUID uuid = UUID.fromString(linkuuid);
			OracleNoSqlDb.TimestampedEntry entry = secondary.getEntryWithTimestamp(uuid, sourceReadRateLimiter);
			if (entry == null) {
				log.warn("Skipping {} because it disappeared from the secondary database during transfer", uuid);
				return;
			}
			if (!primary.putTransferEntry(entry.value(), entry.timestamp(), targetWriteRateLimiter)) {
				existingEntries.incrementAndGet();
			}
			else {
				counter.incrementAndGet();
			}
			int transferred = counter.get();
			int existing = existingEntries.get();
			int total = existing + transferred;
			if (total % 100 == 0) {
				log.info("{} entries transferred, {} entries skipped", transferred, existing);
			}
		}, sourceReadRateLimiter);

		log.info("Transfer completed. Total entries transferred: {}, existing entries skipped: {}",
				counter.get(), existingEntries.get());
	}

	static void main() {
		log.info("Transfer starting");
		try (ApplicationContext context = ApplicationContext.run()) {
			context.getBean(Transfer.class).doTransfer();
			log.info("Transfer complete");
			context.stop();
		}
		catch (Throwable t) {
			log.error("Transfer failure", t);
			System.exit(1);
		}
	}
}
