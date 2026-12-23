# ADR-009: API gateway

Status: Accepted (2026-12-21).

## Context

Clients call order-service directly. The services have their own ports and no shared rules for the request id, for who may call them and for how fast a client may call. ADR-005 puts one module `api-gateway` in `v1.0.0`, without JWT, and names the built-in Redis rate limiter. This record decides the rules of the module before the issues of `v0.5.0` build them.

## Decision

### Runtime and route

- Spring Cloud Gateway Server WebFlux, from the Spring Cloud release train 2025.1.4 ([ADR-005](ADR-005-scope-and-platform.md)). The starter is `spring-cloud-starter-gateway-server-webflux` and its settings are under `spring.cloud.gateway.server.webflux`.
- Port 8080. The gateway has no database and no business logic. It holds routes, filters and settings.
- One route: `/api/orders/**` for `GET` and `POST`. The prefix `/api` is removed, so `POST /api/orders` becomes `POST /orders`.
- The target is the setting `gateway.routes.order.uri` (environment variable `ORDER_SERVICE_URI`, default `http://localhost:8081`).
- The query, the body and the headers pass. The answer passes, except for the `Location` header of the `202` ([ADR-007](ADR-007-order-api.md)): order-service answers `/orders/{id}` and the gateway answers `/api/orders/{id}`.
- inventory-service and payment-service have no route. A path or a method without a route answers `404`. The gateway exposes only `/actuator/health`.

### Correlation id

- The gateway keeps a valid `X-Correlation-Id` of the client and creates a UUID otherwise. A valid id has 1 to 64 visible ASCII characters, as in the filter of order-service.
- The id goes to the downstream request as one value and to the response just before it is sent, also for an error answer. A header of the downstream answer is replaced.
- The gateway writes one log line for each request: method, path, status and the time until the answer starts. The id is in the logging context of the line.

### Internal secret

- The gateway adds the header `X-Internal-Secret` to every downstream request and removes a value that the client sent. The value is the setting `gateway.internal-secret` (environment variable `INTERNAL_SECRET`). The gateway does not start with an empty value.
- order-service requires the header on every path except `/actuator/health`. The path is the normalized path of the servlet, so a path that climbs out of the health path is not let through. A missing or wrong value answers `401` in the error format of ADR-007, with the correlation id. The comparison is made on the SHA-256 digests of both values, so it takes the same time for every value. An empty setting turns the check off, for the tests and for a local run without the gateway, and order-service logs a warning at the start. The value is never logged.
- The secret shows that a call came through the gateway. It does not show who the customer is: there is no authentication ([ADR-005](ADR-005-scope-and-platform.md)).

### Rate limit

- The built-in `RequestRateLimiter` with the Redis rate limiter. There is no Resilience4j ([ADR-005](ADR-005-scope-and-platform.md)).
- The key is the value of `X-Customer-Id`. Without it the key is the address of the client.
- The defaults are 5 requests a second and a burst of 10. A request over the limit answers `429` in the error format of ADR-007, with the headers of the limiter.
- When Redis is not available the requests pass and the gateway logs a warning. Ordering is worth more than the limit.

### Errors

- Every error answer of the gateway is a `ProblemDetail` like in ADR-007: `404` no route, `429` over the limit, `502`, `503` and `504` for the downstream server. The body has no host name, port or stack trace and the answer has the correlation id.
- The connect timeout is 2 seconds and the response timeout 10 seconds. Both are settings.

### Build order

The route, the correlation id and the secret are built. The rate limit and the error answers follow in the next issues of `v0.5.0`. Until then these rules are **Planned**.

### Not decided here

JWT and authentication, TLS, more than one instance of the gateway, a limit for each route.

## Consequences

- A client can change `X-Customer-Id` and so avoid its limit. The address key limits only requests without the header. This goes to the Known limitations.
- With Redis down the limit is gone and ordering works.
- The secret must be set in every environment that has the gateway.
- The system tests get a fourth service.
