package io.radon.http.parser;

import io.radon.http.domain.HttpRequest;
import io.radon.http.domain.HttpResponse;

/**
 * Application code for one request. In this version it runs on the connection's event loop, so it
 * must not block; the execution modes of ADR-003 arrive with the pipeline. If it throws, the client
 * gets a generic 500 and the connection is closed; the exception is only logged.
 */
@FunctionalInterface
public interface HttpHandler {

    void handle(HttpRequest request, HttpResponse response) throws Exception;
}

