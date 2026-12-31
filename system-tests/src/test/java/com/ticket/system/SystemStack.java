package com.ticket.system;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

final class SystemStack implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(SystemStack.class);
    private static final String KAFKA_IMAGE = "apache/kafka:4.1.0";
    private static final String USER = "ticket";
    private static final String PASSWORD = "ticket";
    private static final int POSTGRES_PORT = 5432;
    private static final String INTERNAL_SECRET = "system-test-secret";
    private static final int STOP_TIMEOUT_SECONDS = 30;
    private static final String JAVA_OPTIONS = "-Xmx300m -XX:TieredStopAtLevel=1"
        + " -Dspring.kafka.consumer.properties.session.timeout.ms=6000"
        + " -Dspring.kafka.consumer.properties.heartbeat.interval.ms=2000";

    private final Network network = Network.newNetwork();
    private final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
        .withNetwork(network)
        .withNetworkAliases("postgres")
        .withUsername(USER)
        .withPassword(PASSWORD)
        .withDatabaseName("postgres");
    private final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
        .withNetwork(network)
        .withNetworkAliases("redis")
        .withExposedPorts(6379)
        .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1));
    private final KafkaContainer kafka = new KafkaContainer(DockerImageName.parse(KAFKA_IMAGE))
        .withNetwork(network)
        .withNetworkAliases("kafka")
        .withEnv("KAFKA_HEAP_OPTS", "-Xmx384m -Xms128m");
    private final Map<Service, GenericContainer<?>> services = new EnumMap<>(Service.class);
    private final Map<Service, Map<String, String>> overrides = new EnumMap<>(Service.class);
    private final HttpClient http = HttpClient.newHttpClient();

    private SystemStack(Settings settings) {
        for (Service service : Service.values()) {
            overrides.put(service, new HashMap<>(settings.of(service)));
        }
    }

    static SystemStack start(Settings settings) {
        long begin = System.nanoTime();
        ImageBuilder.buildAll();
        long built = System.nanoTime();
        SystemStack stack = new SystemStack(settings);
        stack.startInfrastructure();
        stack.createDatabases();
        stack.startServices();
        LOGGER.info("The system stack is up: images {} s, containers {} s",
            (built - begin) / 1_000_000_000, (System.nanoTime() - built) / 1_000_000_000);
        return stack;
    }

    synchronized void restart(Service service, String property, String value) {
        restart(service, Map.of(property, value));
    }

    synchronized void restart(Service service, Map<String, String> changes) {
        overrides.get(service).putAll(changes);
        stopGracefully(services.get(service));
        GenericContainer<?> fresh = serviceContainer(service);
        services.put(service, fresh);
        try {
            fresh.start();
        } catch (RuntimeException e) {
            throw new IllegalStateException("The service " + service.serviceName() + " did not restart:\n"
                + logsOf(service), e);
        }
    }

    void pauseRedis() {
        redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
    }

    void unpauseRedis() {
        Boolean paused = redis.getDockerClient()
            .inspectContainerCmd(redis.getContainerId())
            .exec()
            .getState()
            .getPaused();
        if (Boolean.TRUE.equals(paused)) {
            redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
        }
    }

    private static void stopGracefully(GenericContainer<?> container) {
        try {
            container.getDockerClient()
                .stopContainerCmd(container.getContainerId())
                .withTimeout(STOP_TIMEOUT_SECONDS)
                .exec();
        } catch (RuntimeException e) {
            LOGGER.warn("The service did not stop gracefully: {}", e.getMessage());
        }
        container.stop();
    }

    void publish(String topic, String key, String json) {
        String command = "echo '" + key + "|" + json + "' | /opt/kafka/bin/kafka-console-producer.sh"
            + " --bootstrap-server kafka:9093 --topic " + topic
            + " --property parse.key=true --property 'key.separator=|'";
        try {
            Container.ExecResult result = kafka.execInContainer("sh", "-c", command);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("The message was not published: " + result.getStderr());
            }
        } catch (IOException e) {
            throw new IllegalStateException("The message was not published", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing", e);
        }
    }

    String internalSecret() {
        return INTERNAL_SECRET;
    }

    String url(Service service) {
        GenericContainer<?> container = services.get(service);
        return "http://" + container.getHost() + ":" + container.getMappedPort(service.port());
    }

    String containerId(Service service) {
        return services.get(service).getContainerId();
    }

    Map<String, String> environmentOf(Service service) {
        return services.get(service).getEnvMap();
    }

    String health(Service service) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url(service) + "/actuator/health")).GET().build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException e) {
            throw new IllegalStateException("The health of " + service.serviceName() + " could not be read", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading the health", e);
        }
    }

    long count(Service service, String sql, Object... parameters) {
        return query(service, sql, parameters, resultSet -> resultSet.getLong(1));
    }

    String text(Service service, String sql, Object... parameters) {
        return query(service, sql, parameters, resultSet -> resultSet.getString(1));
    }

    void update(Service service, String sql, Object... parameters) {
        try (Connection connection = connect(service);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("The statement failed: " + sql, e);
        }
    }

    @Override
    public void close() {
        services.values().forEach(GenericContainer::stop);
        kafka.stop();
        redis.stop();
        postgres.stop();
        network.close();
    }

    private void startInfrastructure() {
        Startables.deepStart(List.of(postgres, redis, kafka)).join();
    }

    private void createDatabases() {
        for (Service service : Service.values()) {
            if (!service.hasDatabase()) {
                continue;
            }
            try {
                Container.ExecResult result = postgres.execInContainer(
                    "psql", "-U", USER, "-d", "postgres", "-c", "CREATE DATABASE " + service.database());
                if (result.getExitCode() != 0) {
                    throw new IllegalStateException("The database " + service.database() + " was not created: "
                        + result.getStderr());
                }
            } catch (IOException e) {
                throw new IllegalStateException("The database " + service.database() + " was not created", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while creating the databases", e);
            }
        }
    }

    private void startServices() {
        List<GenericContainer<?>> containers = new ArrayList<>();
        for (Service service : Service.values()) {
            GenericContainer<?> container = serviceContainer(service);
            services.put(service, container);
            containers.add(container);
        }
        try {
            Startables.deepStart(containers).join();
        } catch (RuntimeException e) {
            throw new IllegalStateException("The services did not start:\n" + allLogs(), e);
        }
    }

    private GenericContainer<?> serviceContainer(Service service) {
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(ImageBuilder.imageOf(service)))
            .withNetwork(network)
            .withNetworkAliases(service.serviceName())
            .withExposedPorts(service.port())
            .withEnv("JAVA_TOOL_OPTIONS", JAVA_OPTIONS)
            .waitingFor(Wait.forHttp("/actuator/health")
                .forPort(service.port())
                .forStatusCode(200)
                .forResponsePredicate(body -> body.contains("\"UP\""))
                .withStartupTimeout(Duration.ofMinutes(4)));
        if (service.hasDatabase()) {
            container
                .withEnv("POSTGRES_HOST", "postgres")
                .withEnv("POSTGRES_PORT", String.valueOf(POSTGRES_PORT))
                .withEnv("POSTGRES_USER", USER)
                .withEnv("POSTGRES_PASSWORD", PASSWORD)
                .withEnv(service.databaseVariable(), service.database())
                .withEnv("KAFKA_BOOTSTRAP_SERVERS", "kafka:9093");
        }
        if (service == Service.INVENTORY) {
            container.withEnv("REDIS_HOST", "redis").withEnv("REDIS_PORT", "6379");
        }
        if (service == Service.ORDER) {
            container.withEnv("INTERNAL_SECRET", INTERNAL_SECRET);
        }
        if (service == Service.GATEWAY) {
            container
                .withEnv("INTERNAL_SECRET", INTERNAL_SECRET)
                .withEnv("ORDER_SERVICE_URI", "http://" + Service.ORDER.serviceName() + ":" + Service.ORDER.port())
                .withEnv("REDIS_HOST", "redis")
                .withEnv("REDIS_PORT", "6379");
        }
        overrides.get(service).forEach((property, value) -> {
            container.withEnv(EnvironmentNames.of(property), value);
            container.withEnv(EnvironmentNames.placeholderForm(property), value);
        });
        return container;
    }

    private String allLogs() {
        StringBuilder report = new StringBuilder();
        for (Service service : Service.values()) {
            report.append("--- ").append(service.serviceName()).append(" ---\n").append(logsOf(service)).append('\n');
        }
        return report.toString();
    }

    private String logsOf(Service service) {
        try {
            String[] lines = services.get(service).getLogs().split("\n");
            int from = Math.max(0, lines.length - 40);
            return String.join("\n", java.util.Arrays.copyOfRange(lines, from, lines.length));
        } catch (RuntimeException e) {
            return "(no logs: " + e.getMessage() + ")";
        }
    }

    private Connection connect(Service service) throws SQLException {
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(POSTGRES_PORT)
            + "/" + service.database();
        return DriverManager.getConnection(url, USER, PASSWORD);
    }

    private <T> T query(Service service, String sql, Object[] parameters, RowReader<T> reader) {
        try (Connection connection = connect(service);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalStateException("The query returned no row: " + sql);
                }
                return reader.read(resultSet);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The query failed: " + sql, e);
        }
    }

    private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
        for (int index = 0; index < parameters.length; index++) {
            statement.setObject(index + 1, parameters[index]);
        }
    }

    @FunctionalInterface
    private interface RowReader<T> {

        T read(ResultSet resultSet) throws SQLException;
    }
}
