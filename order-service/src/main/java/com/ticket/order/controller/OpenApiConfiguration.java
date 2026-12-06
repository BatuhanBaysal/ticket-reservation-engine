package com.ticket.order.controller;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class OpenApiConfiguration {

    @Bean
    OpenAPI orderServiceApi() {
        return new OpenAPI().info(new Info()
            .title("order-service API")
            .description("Creates an order and reads its state. Every error is a ProblemDetail (RFC 9457).")
            .version("1"));
    }

    @Bean
    OpenApiCustomizer correlationIdCustomizer() {
        return openApi -> {
            if (openApi.getPaths() == null) {
                return;
            }
            openApi.getPaths().values().forEach(path ->
                path.readOperations().forEach(OpenApiConfiguration::describeCorrelationId));
        };
    }

    private static void describeCorrelationId(Operation operation) {
        boolean described = operation.getParameters() != null && operation.getParameters().stream()
            .anyMatch(parameter -> CorrelationIdFilter.HEADER.equals(parameter.getName()));
        if (!described) {
            operation.addParametersItem(new HeaderParameter()
                .name(CorrelationIdFilter.HEADER)
                .description("Connects the request, its messages and its log lines. A value of 1 to 64 visible "
                    + "ASCII characters is kept, otherwise a new id is created.")
                .required(false)
                .schema(new StringSchema().maxLength(64)));
        }
        if (operation.getResponses() != null) {
            operation.getResponses().values().forEach(response ->
                response.addHeaderObject(CorrelationIdFilter.HEADER, new Header()
                    .description("The correlation id of the request")
                    .schema(new StringSchema())));
        }
    }
}
