package com.ticket.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.ticket.inventory.domain.Seat;
import com.ticket.inventory.domain.SeatStatus;
import com.ticket.inventory.repository.SeatRepository;
import java.util.List;
import java.util.stream.IntStream;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"test", "local"})
@Import(TestcontainersConfiguration.class)
class SampleSeatsLocalProfileTest {

    private static final String EVENT_ID = "evt-demo";

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private SeatRepository repository;

    @Autowired
    private SpringLiquibase liquibase;

    @Autowired
    private Environment environment;

    @Test
    void theLocalProfileSetsTheLocalContext() {
        String contexts = environment.getProperty("spring.liquibase.contexts");

        assertThat(contexts).isEqualTo("local");
    }

    @Test
    void createsTwentySeatsForTheDemoEvent() {
        assertThat(seats("")).isEqualTo(20L);
    }

    @Test
    void createsTheSeatsA1ToA20() {
        List<String> seatIds = jdbc.sql("SELECT seat_id FROM seat_inventory WHERE event_id = :event")
            .param("event", EVENT_ID)
            .query(String.class)
            .list();
        List<String> expected = IntStream.rangeClosed(1, 20).mapToObj(number -> "A-" + number).toList();

        assertThat(seatIds).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void makesEverySeatAvailable() {
        assertThat(seats(" AND status = 'AVAILABLE'")).isEqualTo(20L);
    }

    @Test
    void setsThePriceOfEverySeat() {
        assertThat(seats(" AND price = 49.9")).isEqualTo(20L);
    }

    @Test
    void leavesTheSeatsWithoutAHolder() {
        assertThat(seats(" AND held_by_order_id IS NULL AND hold_expires_at IS NULL")).isEqualTo(20L);
    }

    @Test
    void startsTheVersionAtZero() {
        assertThat(seats(" AND version = 0")).isEqualTo(20L);
    }

    @Test
    void createsOnlyOneEvent() {
        Long events = jdbc.sql("SELECT count(DISTINCT event_id) FROM seat_inventory").query(Long.class).single();

        assertThat(events).isEqualTo(1L);
    }

    @Test
    void recordsTheChangeSetWithTheLocalContext() {
        String contexts = jdbc.sql("SELECT contexts FROM databasechangelog WHERE id = '004-sample-seats'")
            .query(String.class)
            .single();

        assertThat(contexts).isEqualTo("local");
    }

    @Test
    void readsASampleSeatThroughTheRepository() {
        Seat seat = repository.findByEventIdAndSeatId(EVENT_ID, "A-1").orElseThrow();

        assertSoftly(softly -> {
            softly.assertThat(seat.getStatus()).isEqualTo(SeatStatus.AVAILABLE);
            softly.assertThat(seat.getPrice()).isEqualByComparingTo("49.9000");
        });
    }

    @Test
    void aSecondRunAddsNoSeats() throws Exception {
        liquibase.afterPropertiesSet();

        assertThat(seats("")).isEqualTo(20L);
    }

    @Test
    void addsTheMissingSeatsWhenSomeExistAlready() throws Exception {
        jdbc.sql("""
                DELETE FROM seat_inventory
                WHERE event_id = 'evt-demo' AND seat_id IN ('A-1', 'A-2', 'A-3', 'A-4', 'A-5')
                """)
            .update();
        jdbc.sql("DELETE FROM databasechangelog WHERE id = '004-sample-seats'").update();

        liquibase.afterPropertiesSet();

        Long recorded = jdbc.sql("SELECT count(*) FROM databasechangelog WHERE id = '004-sample-seats'")
            .query(Long.class)
            .single();
        assertSoftly(softly -> {
            softly.assertThat(seats("")).isEqualTo(20L);
            softly.assertThat(recorded).isEqualTo(1L);
        });
    }

    private Long seats(String condition) {
        return jdbc.sql("SELECT count(*) FROM seat_inventory WHERE event_id = 'evt-demo'" + condition)
            .query(Long.class)
            .single();
    }
}
