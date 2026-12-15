package com.momna.platform.database;

import java.sql.SQLException;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import liquibase.integration.spring.SpringLiquibase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Creates the application schema ({@code momna.database.schema}, env {@code DATABASE_SCHEMA}) before
 * Liquibase runs. Liquibase creates its own tables in that schema before the first migration, so the
 * schema cannot come from a migration. The schema is created only when it is missing, so a database
 * user without the CREATE privilege works against a schema prepared in advance.
 */
@Configuration(proxyBeanMethods = false)
public class DatabaseSchemaConfiguration {
    private static final Logger log = LoggerFactory.getLogger(DatabaseSchemaConfiguration.class);
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    @Bean
    static BeanPostProcessor applicationSchemaCreator() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof SpringLiquibase liquibase) {
                    ensureSchema(liquibase.getDataSource(), liquibase.getLiquibaseSchema());
                    ensureSchema(liquibase.getDataSource(), liquibase.getDefaultSchema());
                }
                return bean;
            }
        };
    }

    static void ensureSchema(DataSource dataSource, String schema) {
        if (schema == null || schema.isBlank()) {
            return;
        }
        if (!IDENTIFIER.matcher(schema).matches()) {
            throw new IllegalStateException("Database schema must be a lower-case SQL identifier: " + schema);
        }
        try (var connection = dataSource.getConnection()) {
            try (var exists = connection.prepareStatement("SELECT 1 FROM pg_namespace WHERE nspname = ?")) {
                exists.setString(1, schema);
                try (var rows = exists.executeQuery()) {
                    if (rows.next()) {
                        return;
                    }
                }
            }
            try (var create = connection.createStatement()) {
                create.execute("CREATE SCHEMA IF NOT EXISTS \"" + schema + "\"");
            }
            log.info("Created database schema {}", schema);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not create database schema " + schema, e);
        }
    }
}
