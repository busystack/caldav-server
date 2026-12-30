package org.busystack.caldav.config;

import javax.sql.DataSource;
import org.busystack.dav.identity.IdentityMigrations;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class DatabaseMigrations {
  @Bean
  FlywayMigrationStrategy migrationOrder(DataSource database) {
    return legacy ->
        IdentityMigrations.migrate(
            database,
            legacy::migrate,
            () ->
                IdentityMigrations.stream(database, "caldav_migrations", "classpath:db/caldav")
                    .migrate());
  }
}
