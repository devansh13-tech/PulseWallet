package com.pulsewallet.pulsewallet.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

class ProductionDatabaseUrlPropertiesTest {

    @Test
    void productionDatasourceUrlSupportsRenderAndJdbcUrls() throws IOException {
        Properties productionProperties = new Properties();
        try (var input = new ClassPathResource("application-prod.properties").getInputStream()) {
            productionProperties.load(input);
        }

        String datasourceUrl = productionProperties.getProperty("spring.datasource.url");
        MockEnvironment renderEnvironment = new MockEnvironment()
                .withProperty("RENDER_DATABASE_URL", "postgresql://user:password@db.internal:5432/pulsewallet");
        MockEnvironment jdbcEnvironment = new MockEnvironment()
                .withProperty("DATABASE_URL", "jdbc:postgresql://db.example:5432/pulsewallet");

        assertThat(renderEnvironment.resolveRequiredPlaceholders(datasourceUrl))
                .isEqualTo("jdbc:postgresql://user:password@db.internal:5432/pulsewallet");
        assertThat(jdbcEnvironment.resolveRequiredPlaceholders(datasourceUrl))
                .isEqualTo("jdbc:postgresql://db.example:5432/pulsewallet");
    }
}
