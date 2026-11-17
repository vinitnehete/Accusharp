package com.accusharp.hrms.config;

import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * How Hibernate talks to the database, for every profile - set here rather than
 * in {@code application.properties} because the test suite has its own copy of
 * that file, and these settings are exactly what {@code QueryCountPerformanceTest}
 * has to see.
 */
@Configuration
public class JpaPerformanceConfig {

    /** Rows of one lazy link loaded per statement - see {@link #hibernateTuning()}. */
    static final int BATCH_FETCH_SIZE = 100;

    /** Rows per JDBC batch on write. */
    static final int JDBC_BATCH_SIZE = 50;

    @Bean
    HibernatePropertiesCustomizer hibernateTuning() {
        return properties -> {
            // A list of employees touches department, designation, category,
            // employment type, supervisor and company on every row. Without this
            // each different one is its own SELECT; with it they load in groups.
            properties.put("hibernate.default_batch_fetch_size", BATCH_FETCH_SIZE);
            // Regenerating a month updates ~30 attendance rows per employee:
            // send them together. (Inserts into IDENTITY tables cannot batch -
            // the database must hand back each id.)
            properties.put("hibernate.jdbc.batch_size", JDBC_BATCH_SIZE);
            properties.put("hibernate.order_inserts", true);
            properties.put("hibernate.order_updates", true);
        };
    }
}
