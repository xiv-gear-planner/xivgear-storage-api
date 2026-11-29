package gg.xp;

import io.micronaut.context.ApplicationContext;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import oracle.nosql.driver.util.SimpleRateLimiter;
import oracle.nosql.driver.values.MapValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@Singleton
public class Backup {
	private static final Logger log = LoggerFactory.getLogger(Backup.class);
	private static final DateTimeFormatter BACKUP_DIRECTORY_FORMAT =
			DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss");

	private final OracleNoSqlDb db;

	public Backup(@Named("primary") OracleNoSqlDb db) {
		this.db = db;
	}

	private void doBackup(File outdir) {
		if (outdir.exists()) {
			if (!outdir.isDirectory()) {
				throw new IllegalArgumentException(outdir.getAbsolutePath() + " is not a directory");
			}
		}
		else if (!outdir.mkdirs()) {
			throw new IllegalStateException("Could not create directory " + outdir.getAbsolutePath());
		}

		SimpleRateLimiter readRateLimiter = db.createReadRateLimiter();
		long rowCount = db.countRows(readRateLimiter);
		log.info("Row count: {}", rowCount);
		Path outPath = outdir.toPath();
		AtomicInteger counter = new AtomicInteger();
		db.iterateAll((String linkuuid) -> {
			UUID uuid = UUID.fromString(linkuuid);
			OracleNoSqlDb.TimestampedEntry entry = db.getEntryWithTimestamp(uuid, readRateLimiter);
			if (entry == null) {
				log.warn("Skipping {} because it disappeared from the database during backup", uuid);
				return;
			}
			MapValue value = entry.value();
			value.get("datavalue").asMap().put("timestamp", entry.timestamp());
			Path out = outPath.resolve(uuid + ".json");
			try {
				Files.writeString(out, value.toJson(), StandardCharsets.UTF_8);
				var count = counter.incrementAndGet();
				if (count % 100 == 0) {
					log.info("{} rows written", count);
				}
				Thread.sleep(10);
			}
			catch (IOException | InterruptedException e) {
				throw new IllegalStateException("Could not write backup entry", e);
			}
		}, readRateLimiter);
		log.info("Backup completed. Total rows: {}, Expected rows: {}", counter.get(), rowCount);
	}

	static void main() {
		log.info("Backup starting");
		try (ApplicationContext context = ApplicationContext.run()) {
			String timestamp = LocalDateTime.now().format(BACKUP_DIRECTORY_FORMAT);
			context.getBean(Backup.class).doBackup(new File("backups", timestamp));
			log.info("Backup complete");
			context.stop();
		}
		catch (Throwable t) {
			log.error("Backup failure", t);
			System.exit(1);
		}
	}
}
