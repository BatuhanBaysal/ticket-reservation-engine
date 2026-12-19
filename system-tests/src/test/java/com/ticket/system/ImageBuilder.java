package com.ticket.system;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ImageBuilder {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImageBuilder.class);
    private static final int TAIL_LINES = 60;
    private static final Map<Service, CompletableFuture<String>> IMAGES = new ConcurrentHashMap<>();

    private ImageBuilder() {
    }

    static void buildAll() {
        List<CompletableFuture<String>> builds = Arrays.stream(Service.values()).map(ImageBuilder::start).toList();
        builds.forEach(CompletableFuture::join);
    }

    static String imageOf(Service service) {
        return start(service).join();
    }

    private static CompletableFuture<String> start(Service service) {
        return IMAGES.computeIfAbsent(service, key -> CompletableFuture.supplyAsync(() -> build(key)));
    }

    private static String build(Service service) {
        String image = "ticket-system-test/" + service.serviceName() + ":local";
        long begin = System.nanoTime();
        List<String> command = List.of(
            "docker", "build", "--progress=plain", "-f", service.serviceName() + "/Dockerfile", "-t", image, ".");
        try {
            Process process = new ProcessBuilder(command)
                .directory(repositoryRoot().toFile())
                .redirectErrorStream(true)
                .start();
            Deque<String> tail = new ArrayDeque<>();
            try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                reader.lines().forEach(line -> {
                    if (tail.size() == TAIL_LINES) {
                        tail.removeFirst();
                    }
                    tail.addLast(line);
                });
            }
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IllegalStateException("The image of " + service.serviceName()
                    + " did not build (exit " + exit + "):\n" + String.join("\n", tail));
            }
            LOGGER.info("Built the image of {} in {} s", service.serviceName(), (System.nanoTime() - begin) / 1_000_000_000);
            return image;
        } catch (IOException e) {
            throw new IllegalStateException("The command docker could not run. Is the Docker CLI installed?", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The build of " + service.serviceName() + " was interrupted", e);
        }
    }

    private static Path repositoryRoot() {
        Path directory = Path.of("").toAbsolutePath();
        while (directory != null) {
            if (Files.exists(directory.resolve("inventory-service").resolve("Dockerfile"))) {
                return directory;
            }
            directory = directory.getParent();
        }
        throw new IllegalStateException("The root of the repository was not found");
    }
}
