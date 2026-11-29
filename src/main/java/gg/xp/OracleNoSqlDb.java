package gg.xp;

import io.micronaut.oraclecloud.core.OracleCloudAuthConfigurationProperties;
import jakarta.annotation.PreDestroy;
import oracle.nosql.driver.NoSQLHandle;
import oracle.nosql.driver.NoSQLHandleConfig;
import oracle.nosql.driver.NoSQLHandleFactory;
import oracle.nosql.driver.iam.SignatureProvider;
import oracle.nosql.driver.ops.GetRequest;
import oracle.nosql.driver.ops.GetResult;
import oracle.nosql.driver.ops.PutRequest;
import oracle.nosql.driver.ops.QueryIterableResult;
import oracle.nosql.driver.ops.QueryRequest;
import oracle.nosql.driver.ops.QueryResult;
import oracle.nosql.driver.ops.GetTableRequest;
import oracle.nosql.driver.ops.TableLimits;
import oracle.nosql.driver.ops.TableResult;
import oracle.nosql.driver.ops.PutResult;
import oracle.nosql.driver.util.SimpleRateLimiter;
import oracle.nosql.driver.values.FieldValue;
import oracle.nosql.driver.values.JsonOptions;
import oracle.nosql.driver.values.MapValue;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

public class OracleNoSqlDb implements Database {

	private static final Logger log = LoggerFactory.getLogger(OracleNoSqlDb.class);

	private final String databaseName;
	private final NoSQLHandle handle;
	private final String tableName;
	private final BulkTransferConfig bulkTransferConfig;
	private final LongAdder retrievals = new LongAdder();
	private final LongAdder creations = new LongAdder();

	public OracleNoSqlDb(
			String databaseName,
			DbConfig config,
			BulkTransferConfig bulkTransferConfig,
			OracleCloudAuthConfigurationProperties authConfig) {
		this.databaseName = databaseName;
		handle = createHandle(config, authConfig);
		tableName = validateTableName(config.tableName());
		this.bulkTransferConfig = bulkTransferConfig;
	}

	private static NoSQLHandle createHandle(
			DbConfig config, OracleCloudAuthConfigurationProperties authConfig) {
		SignatureProvider authProvider = createSignatureProvider(authConfig);
		NoSQLHandleConfig handleConfig = new NoSQLHandleConfig(driverEndpoint(config.endpoint()))
				.setRequestTimeout(5_000)
				.setAuthorizationProvider(authProvider)
				.configureDefaultRetryHandler(5, 1_000);
		if (config.compartmentId() != null) {
			handleConfig.setDefaultCompartment(config.compartmentId());
		}
		return NoSQLHandleFactory.createNoSQLHandle(handleConfig);
	}

	private static String driverEndpoint(URL endpoint) {
		return endpoint.getProtocol() + "://" + endpoint.getAuthority();
	}

	private static SignatureProvider createSignatureProvider(
			OracleCloudAuthConfigurationProperties authConfig) {
		var auth = authConfig.getBuilder().build();
		try (InputStream privateKey = auth.getPrivateKey()) {
			if (privateKey == null) {
				throw new IllegalStateException("OCI private key must be configured");
			}
			String privateKeyPem = new String(privateKey.readAllBytes(), StandardCharsets.UTF_8);
			char[] passphrase = auth.getPassphraseCharacters();
			return new SignatureProvider(
					auth.getTenantId(),
					auth.getUserId(),
					auth.getFingerprint(),
					privateKeyPem,
					passphrase == null ? null : passphrase.clone());
		}
		catch (IOException e) {
			throw new IllegalStateException("Could not read OCI private key", e);
		}
	}

	@PreDestroy
	void close() {
		handle.close();
	}

//	public long countRows() {
//		return countRows(createReadRateLimiter());
//	}

	long countRows(SimpleRateLimiter readRateLimiter) {
		long total = 0;
		try (QueryRequest queryRequest = new QueryRequest()) {
			queryRequest.setStatement("SELECT count(*) AS ct FROM " + tableName)
					.setTimeout(bulkTransferConfig.requestTimeoutMs());
			queryRequest.setReadRateLimiter(readRateLimiter);
			do {
				QueryResult res = handle.query(queryRequest);
				for (MapValue row : res.getResults()) {
					total = row.get("ct").getLong();
				}
			} while (!queryRequest.isDone());
		}
		log.info("Results: {}", total);
		return total;
	}

	@Override
	public @Nullable String getShortlink(UUID uuid) {
		GetResult linkuuid = handle.get(new GetRequest()
				.setTableName(tableName)
				.setKey(new MapValue().put("linkuuid", uuid.toString())));
		MapValue value = linkuuid.getValue();
		if (value == null) {
			return null;
		}
		retrievals.increment();
		MapValue dataMap = value.get("datavalue").asMap();
		dataMap.put("timestamp", timestamp(value, linkuuid.getModificationTime()));
		return dataMap.toString();
	}

	@Override
	public void putShortLink(UUID uuid, String payload) {
		creations.increment();
		MapValue value = new MapValue()
				.put("linkuuid", uuid.toString())
				.put("hash", (long) payload.hashCode())
				.putFromJson("datavalue", payload, new JsonOptions())
				.put("timestamp", new Timestamp(System.currentTimeMillis()));
		handle.put(new PutRequest().setTableName(tableName).setValue(value));
	}

	@Nullable TimestampedEntry getEntryWithTimestamp(UUID uuid, SimpleRateLimiter readRateLimiter) {
		GetRequest request = new GetRequest()
				.setTableName(tableName)
				.setTimeout(bulkTransferConfig.requestTimeoutMs())
				.setKey(new MapValue().put("linkuuid", uuid.toString()));
		request.setReadRateLimiter(readRateLimiter);
		GetResult result = handle.get(request);
		MapValue value = result.getValue();
		if (value == null) {
			return null;
		}
		return new TimestampedEntry(value, timestamp(value, result.getModificationTime()));
	}

	boolean putTransferEntry(MapValue value, long timestamp, SimpleRateLimiter writeRateLimiter) {
		value.put("timestamp", new Timestamp(timestamp));
		PutRequest request = new PutRequest()
				.setTableName(tableName)
				.setTimeout(bulkTransferConfig.requestTimeoutMs())
				.setReturnRow(false)
				.setValue(value);
		if (!bulkTransferConfig.overwriteExistingEntries()) {
			request.setOption(PutRequest.Option.IfAbsent);
		}
		request.setWriteRateLimiter(writeRateLimiter);
		PutResult result = handle.put(request);
		if (result.getVersion() == null) {
			return false;
		}
		creations.increment();
		return true;
	}

	public String databaseName() {
		return databaseName;
	}

	public DatabaseStats getStats() {
		return new DatabaseStats(retrievals.sum(), creations.sum());
	}

	void iterateAll(Consumer<String> consumer, SimpleRateLimiter readRateLimiter) {
		QueryRequest query = new QueryRequest()
				.setStatement("select linkuuid from " + tableName)
				.setTimeout(bulkTransferConfig.requestTimeoutMs());
		query.setReadRateLimiter(readRateLimiter);
		try (QueryIterableResult iter = handle.queryIterable(query)) {
			for (MapValue entry : iter) {
				consumer.accept(entry.get("linkuuid").getString());
			}
		}
	}

	SimpleRateLimiter createReadRateLimiter() {
		TableLimits limits = getProvisionedTableLimits("read");
		double readRateLimit = limits.getReadUnits() * bulkTransferConfig.readRatePercent() / 100.0;
		log.info("{} read rate limit: {} read units/sec ({}% of {} provisioned read units)",
				databaseName, readRateLimit, bulkTransferConfig.readRatePercent(), limits.getReadUnits());
		return new SimpleRateLimiter(readRateLimit);
	}

	SimpleRateLimiter createTransferWriteRateLimiter() {
		TableLimits limits = getProvisionedTableLimits("transfer write");
		double writeRateLimit = limits.getWriteUnits() * bulkTransferConfig.writeRatePercent() / 100.0;
		log.info("{} transfer write rate limit: {} write units/sec ({}% of {} provisioned write units)",
				databaseName, writeRateLimit, bulkTransferConfig.writeRatePercent(), limits.getWriteUnits());
		return new SimpleRateLimiter(writeRateLimit);
	}

	private TableLimits getProvisionedTableLimits(String operation) {
		TableResult table = handle.getTable(new GetTableRequest().setTableName(tableName));
		TableLimits limits = table.getTableLimits();
		if (limits == null || limits.getMode() != TableLimits.CapacityMode.PROVISIONED) {
			throw new IllegalStateException(operation + " requires a provisioned table with capacity limits");
		}
		return limits;
	}

	private static long timestamp(MapValue value, long modificationTime) {
		if (value.getType("timestamp") == FieldValue.Type.TIMESTAMP) {
			return value.getTimestamp("timestamp").getTime();
		}
		return modificationTime;
	}

	record TimestampedEntry(MapValue value, long timestamp) {
	}

	private static String validateTableName(String tableName) {
		if (tableName == null || !tableName.matches("[A-Za-z][A-Za-z0-9_]*")) {
			throw new IllegalArgumentException("Invalid Oracle NoSQL table name: " + tableName);
		}
		return tableName;
	}
}
