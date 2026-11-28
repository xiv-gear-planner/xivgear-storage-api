package gg.xp;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.oraclecloud.core.OracleCloudAuthConfigurationProperties;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

@Factory
@Requires(notEnv = "test")
final class OracleNoSqlDbFactory {

	private OracleNoSqlDbFactory() {
	}

	@Context
	@Named("primary")
	static OracleNoSqlDb primary(
			DbConfig config,
			BulkTransferConfig bulkTransferConfig,
			OracleCloudAuthConfigurationProperties authConfig) {
		return new OracleNoSqlDb("primary", config, bulkTransferConfig, authConfig);
	}

	@Context
	@Named("secondary")
	@Requires(property = "oracle-nosql-secondary.endpoint")
	static OracleNoSqlDb secondary(
			SecondaryDbConfig config,
			BulkTransferConfig bulkTransferConfig,
			OracleCloudAuthConfigurationProperties authConfig) {
		return new OracleNoSqlDb("secondary", configToDbConfig(config), bulkTransferConfig, authConfig);
	}

	private static DbConfig configToDbConfig(SecondaryDbConfig config) {
		return new DbConfig(
				config.endpoint(),
				config.tableName(),
				config.compartmentId());
	}
}
