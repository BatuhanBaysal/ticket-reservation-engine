package com.ticket.system;

enum Service {
    INVENTORY("inventory-service", 8082, "INVENTORY_DB_NAME", "inventory_db"),
    ORDER("order-service", 8081, "ORDER_DB_NAME", "order_db"),
    PAYMENT("payment-service", 8083, "PAYMENT_DB_NAME", "payment_db"),
    GATEWAY("api-gateway", 8080, null, null);

    private final String serviceName;
    private final int port;
    private final String databaseVariable;
    private final String database;

    Service(String serviceName, int port, String databaseVariable, String database) {
        this.serviceName = serviceName;
        this.port = port;
        this.databaseVariable = databaseVariable;
        this.database = database;
    }

    String serviceName() {
        return serviceName;
    }

    int port() {
        return port;
    }

    boolean hasDatabase() {
        return database != null;
    }

    String databaseVariable() {
        return databaseVariable;
    }

    String database() {
        return database;
    }
}
