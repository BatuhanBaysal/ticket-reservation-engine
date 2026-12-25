package com.ticket.gateway;

import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.reactive.server.WebTestClient;

class RateLimitConcurrencyTest extends RateLimitGatewayTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(RateLimitConcurrencyTest.class);
    private static final int REQUESTS = 100;
    private static final int CUSTOMERS = 5;
    private static final int REQUESTS_OF_A_CUSTOMER = 20;
    private static final List<Long> ACCEPTED = new CopyOnWriteArrayList<>();
    private static final List<Long> DURATIONS = new CopyOnWriteArrayList<>();

    private WebTestClient patient;

    @AfterAll
    static void summarize() {
        LOGGER.info("rate limit concurrency: {} rounds, accepted from {} to {} (burst {}), longest round {} ms",
            ACCEPTED.size(),
            ACCEPTED.stream().mapToLong(Long::longValue).min().orElse(0),
            ACCEPTED.stream().mapToLong(Long::longValue).max().orElse(0),
            BURST,
            DURATIONS.stream().mapToLong(Long::longValue).max().orElse(0));
    }

    @BeforeEach
    void warmUp() {
        patient = client.mutate().responseTimeout(Duration.ofSeconds(30)).build();
        statusOf(orderOf("warm-up-" + UUID.randomUUID()));
        STUB.reset();
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aHundredRequestsOfOneCustomerLetTheBurstPass() {
        String customer = "customer-" + UUID.randomUUID();
        List<Callable<Integer>> tasks = IntStream.range(0, REQUESTS)
            .<Callable<Integer>>mapToObj(number -> () -> statusOf(patient, customer))
            .toList();

        long start = System.nanoTime();
        List<Integer> statuses = ConcurrentRunner.runTogether(tasks);
        long millis = (System.nanoTime() - start) / 1_000_000;

        long accepted = count(statuses, 200);
        long rejected = count(statuses, 429);
        measure("one customer", accepted, rejected, millis);
        assertSoftly(softly -> {
            softly.assertThat(others(statuses)).as("other statuses").isEmpty();
            softly.assertThat(accepted + rejected).isEqualTo(REQUESTS);
            softly.assertThat(accepted).isBetween((long) BURST, mostAllowed(millis));
            softly.assertThat(STUB.count()).isEqualTo((int) accepted);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void fiveCustomersAtTheSameMomentAreLimitedEachOnItsOwn() {
        List<String> customers = IntStream.range(0, CUSTOMERS)
            .mapToObj(number -> "customer-" + UUID.randomUUID())
            .toList();
        List<Callable<Answer>> tasks = new ArrayList<>();
        for (String customer : customers) {
            for (int number = 0; number < REQUESTS_OF_A_CUSTOMER; number++) {
                tasks.add(() -> new Answer(customer, statusOf(patient, customer)));
            }
        }
        Collections.shuffle(tasks);

        long start = System.nanoTime();
        List<Answer> answers = ConcurrentRunner.runTogether(tasks);
        long millis = (System.nanoTime() - start) / 1_000_000;

        Map<String, Long> accepted = answers.stream()
            .filter(answer -> answer.status() == 200)
            .collect(Collectors.groupingBy(Answer::customer, Collectors.counting()));
        Map<String, Long> rejected = answers.stream()
            .filter(answer -> answer.status() == 429)
            .collect(Collectors.groupingBy(Answer::customer, Collectors.counting()));
        long totalAccepted = accepted.values().stream().mapToLong(Long::longValue).sum();
        measure("five customers", totalAccepted / CUSTOMERS, rejected.values().stream().mapToLong(Long::longValue).sum() / CUSTOMERS, millis);
        assertSoftly(softly -> {
            softly.assertThat(others(answers.stream().map(Answer::status).toList())).as("other statuses").isEmpty();
            for (String customer : customers) {
                long own = accepted.getOrDefault(customer, 0L);
                softly.assertThat(own).as("accepted of " + customer).isBetween((long) BURST, mostAllowed(millis));
                softly.assertThat(own + rejected.getOrDefault(customer, 0L))
                    .as("answers of " + customer).isEqualTo(REQUESTS_OF_A_CUSTOMER);
            }
            softly.assertThat(STUB.count()).isEqualTo((int) totalAccepted);
        });
    }

    @RepeatedTest(value = 20, name = "round {currentRepetition} of {totalRepetitions}")
    void aHundredRequestsWithoutTheHeaderShareOneAddressBucket() {
        List<Callable<Integer>> tasks = IntStream.range(0, REQUESTS)
            .<Callable<Integer>>mapToObj(number -> () -> statusOf(patient, null))
            .toList();

        long start = System.nanoTime();
        List<Integer> statuses = ConcurrentRunner.runTogether(tasks);
        long millis = (System.nanoTime() - start) / 1_000_000;

        long accepted = count(statuses, 200);
        long rejected = count(statuses, 429);
        measure("one address", accepted, rejected, millis);
        assertSoftly(softly -> {
            softly.assertThat(others(statuses)).as("other statuses").isEmpty();
            softly.assertThat(accepted + rejected).isEqualTo(REQUESTS);
            softly.assertThat(accepted).isBetween((long) BURST, mostAllowed(millis));
            softly.assertThat(STUB.count()).isEqualTo((int) accepted);
        });
    }

    private static int statusOf(WebTestClient webClient, String customer) {
        WebTestClient.RequestHeadersSpec<?> request = webClient.get().uri("/api/orders/1");
        if (customer != null) {
            request = request.header("X-Customer-Id", customer);
        }
        return request.exchange().expectBody().returnResult().getStatus().value();
    }

    private static long count(List<Integer> statuses, int status) {
        return statuses.stream().filter(value -> value == status).count();
    }

    private static Set<Integer> others(List<Integer> statuses) {
        return statuses.stream().filter(value -> value != 200 && value != 429).collect(Collectors.toSet());
    }

    private static long mostAllowed(long millis) {
        return BURST + millis / 1000 + 1;
    }

    private static void measure(String what, long accepted, long rejected, long millis) {
        ACCEPTED.add(accepted);
        DURATIONS.add(millis);
        LOGGER.info("rate limit, {}: accepted {}, rejected {}, {} ms", what, accepted, rejected, millis);
    }

    private record Answer(String customer, int status) {
    }
}
