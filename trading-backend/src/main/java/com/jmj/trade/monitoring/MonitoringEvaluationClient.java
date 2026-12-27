package com.jmj.trade.monitoring;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Objects;

@Component
final class MonitoringEvaluationClient implements MonitoringEvaluator {

    private final RestClient restClient;

    MonitoringEvaluationClient(
            @Value("${analysis.service.base-url:http://localhost:8000}") String baseUrl,
            @Value("${analysis.service.connect-timeout:PT2S}") Duration connectTimeout,
            @Value("${analysis.service.read-timeout:PT10S}") Duration readTimeout
    ) {
        var client = HttpClient.newBuilder()
                .connectTimeout(positive(connectTimeout))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(positive(readTimeout));
        this.restClient = RestClient.builder()
                .baseUrl(Objects.requireNonNull(baseUrl, "baseUrl"))
                .requestFactory(factory)
                .build();
    }

    @Override
    public JsonNode evaluate(MonitoringEvaluationContract.Request request) {
        JsonNode response;
        try {
            response = restClient.post()
                    .uri("/internal/v1/monitoring/evaluations")
                    .body(Objects.requireNonNull(request, "request"))
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException exception) {
            throw new MonitoringEvaluationException(classifyStatus(exception.getStatusCode().value()), exception);
        } catch (ResourceAccessException exception) {
            var timeout = exception.getCause() instanceof SocketTimeoutException;
            throw new MonitoringEvaluationException(timeout ? "TIMEOUT" : "UNAVAILABLE", exception);
        }
        if (response == null || response.isNull()) {
            throw new MonitoringEvaluationException("EMPTY_RESPONSE",
                    new IllegalStateException("analysis service returned an empty monitoring result"));
        }
        return response;
    }

    /** Classify by numeric HTTP status so the code is stable across Spring versions. */
    private static String classifyStatus(int status) {
        if (status == 422) {
            return "HTTP_422";
        }
        if (status >= 500) {
            return "HTTP_5XX";
        }
        if (status >= 400) {
            return "HTTP_4XX";
        }
        return "HTTP_" + status;
    }

    private static Duration positive(Duration value) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("monitoring timeout must be positive");
        }
        return value;
    }
}
