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

- The built-in `RequestRateLimiter` filter with the Redis rate limiter, a token bucket in a Lua script. There is no Resilience4j ([ADR-005](ADR-005-scope-and-platform.md)).
- The key is `customer:` and the value of `X-Customer-Id`. Without the header, with a blank one or with one longer than 64 characters (the limit of ADR-007) the key is `address:` and the address of the client, so a client cannot fill Redis with long keys. The address is the one of the connection: there is no proxy in front of the gateway and `X-Forwarded-For` is not trusted. A request without a key passes.
- The defaults are 5 requests a second and a burst of 10 (`gateway.rate-limit.replenish-rate` and `burst-capacity`). The limit can be turned off with `gateway.rate-limit.enabled`.
- A request over the limit answers `429` in the error format of ADR-007. The built-in filter sets the status and the headers of the limiter and writes no body, so the gateway writes the body when a response ends with `429` and these headers. The limiter adds `X-RateLimit-Remaining`, `X-RateLimit-Replenish-Rate`, `X-RateLimit-Burst-Capacity` and `X-RateLimit-Requested-Tokens` to every answer of the route. A `429` of the downstream server passes unchanged.
- When Redis is not available the requests pass: the limiter answers "allowed" with `X-RateLimit-Remaining: -1`. The Redis client has timeouts of 500 ms, so a stopped Redis does not hold a request. The gateway logs one warning in 30 seconds. Ordering is worth more than the limit. Redis is not part of the health of the gateway.

### Errors

- Every error answer of the gateway is a `ProblemDetail` like in ADR-007, with the correlation id. The body is made from the status only: it never has the message of an exception, a host name, a port or a stack trace. The log has them.
- The status follows the error: `503` when the downstream server refuses the connection or its host is unknown, `504` when the connect timeout or the response timeout passes, `502` when the connection closes or another network error happens, `404` when no route matches, `429` over the limit and `500` for any other error of the gateway. A status of the downstream server, also an error status, passes unchanged.
- The connect timeout is 2 seconds and the response timeout 10 seconds (`gateway.timeouts.connect` and `gateway.timeouts.response`).

### Build order

The route, the correlation id, the secret, the rate limit and the error answers are built.

### Not decided here

JWT and authentication, TLS, more than one instance of the gateway, a limit for each route.

## Consequences

- A client can change `X-Customer-Id` and so avoid its limit. The address key limits only requests without the header. This goes to the Known limitations.
- With Redis down the limit is gone and ordering works.
- The secret must be set in every environment that has the gateway.
- The system tests get a fourth service.
