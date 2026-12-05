package com.ticket.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class SampleSeatsDefaultProfileTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private Environment environment;

    @Test
    void theTestProfileRunsTheDefaultContext() {
        String contexts = environment.getProperty("spring.liquibase.contexts");

        assertThat(contexts).isEqualTo("default");
    }

    @Test
    void doesNotRunTheSampleChangeSet() {
        Long recorded = jdbc.sql("SELECT count(*) FROM databasechangelog WHERE id = '004-sample-seats'")
            .query(Long.class)
            .single();

        assertThat(recorded).isZero();
    }

    @Test
    void createsNoSampleSeats() {
        Long seats = jdbc.sql("SELECT count(*) FROM seat_inventory WHERE event_id = 'evt-demo'")
            .query(Long.class)
            .single();

        assertThat(seats).isZero();
    }
}
