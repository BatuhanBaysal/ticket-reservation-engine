package com.ticket.order.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OpenApiCustomizer;

class OpenApiConfigurationTest {

    private static final String HEADER = "X-Correlation-Id";

    private final OpenApiConfiguration configuration = new OpenApiConfiguration();
    private final OpenApiCustomizer customizer = configuration.correlationIdCustomizer();

    @Test
    void namesTheApi() {
        Info info = configuration.orderServiceApi().getInfo();

        assertSoftly(softly -> {
            softly.assertThat(info.getTitle()).isEqualTo("order-service API");
            softly.assertThat(info.getVersion()).isEqualTo("1");
        });
    }

    @Test
    void addsTheCorrelationIdParameterToEveryOperation() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);

        assertSoftly(softly -> operations(openApi).forEach(operation ->
            softly.assertThat(parameterNames(operation)).contains(HEADER)));
    }

    @Test
    void putsTheCorrelationIdParameterInTheHeader() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);

        Parameter parameter = correlationIdParameter(operations(openApi).get(0));
        assertThat(parameter.getIn()).isEqualTo("header");
    }

    @Test
    void makesTheCorrelationIdParameterOptional() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);

        Parameter parameter = correlationIdParameter(operations(openApi).get(0));
        assertThat(parameter.getRequired()).isFalse();
    }

    @Test
    void addsTheCorrelationIdHeaderToEveryResponse() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);

        assertSoftly(softly -> operations(openApi).forEach(operation ->
            operation.getResponses().values().forEach(response ->
                softly.assertThat(response.getHeaders()).containsKey(HEADER))));
    }

    @Test
    void keepsTheParametersThatExistAlready() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);

        assertThat(parameterNames(operations(openApi).get(0))).contains("Idempotency-Key");
    }

    @Test
    void doesNotAddTheParameterTwice() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);
        customizer.customise(openApi);

        long count = parameterNames(operations(openApi).get(0)).stream().filter(HEADER::equals).count();
        assertThat(count).isEqualTo(1L);
    }

    @Test
    void doesNotAddTheResponseHeaderTwice() {
        OpenAPI openApi = describedApi();

        customizer.customise(openApi);
        customizer.customise(openApi);

        ApiResponse response = operations(openApi).get(0).getResponses().get("200");
        assertThat(response.getHeaders()).hasSize(1);
    }

    @Test
    void doesNothingWithoutPaths() {
        assertThatCode(() -> customizer.customise(new OpenAPI())).doesNotThrowAnyException();
    }

    @Test
    void handlesAnOperationWithoutResponses() {
        OpenAPI openApi = new OpenAPI().paths(new Paths().addPathItem("/x", new PathItem().get(new Operation())));

        customizer.customise(openApi);

        assertThat(parameterNames(operations(openApi).get(0))).containsExactly(HEADER);
    }

    private static OpenAPI describedApi() {
        return new OpenAPI().paths(new Paths()
            .addPathItem("/orders", new PathItem().post(operation()))
            .addPathItem("/orders/{id}", new PathItem().get(operation())));
    }

    private static Operation operation() {
        return new Operation()
            .addParametersItem(new Parameter().name("Idempotency-Key").in("header"))
            .responses(new ApiResponses()
                .addApiResponse("200", new ApiResponse().description("ok"))
                .addApiResponse("404", new ApiResponse().description("missing")));
    }

    private static List<Operation> operations(OpenAPI openApi) {
        return openApi.getPaths().values().stream().flatMap(path -> path.readOperations().stream()).toList();
    }

    private static List<String> parameterNames(Operation operation) {
        return operation.getParameters().stream().map(Parameter::getName).toList();
    }

    private static Parameter correlationIdParameter(Operation operation) {
        return operation.getParameters().stream()
            .filter(parameter -> HEADER.equals(parameter.getName()))
            .findFirst()
            .orElseThrow();
    }
}
