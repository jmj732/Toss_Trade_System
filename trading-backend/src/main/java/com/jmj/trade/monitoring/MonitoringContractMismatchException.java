package com.jmj.trade.monitoring;

/**
 * The analysis-service response violated the evaluation contract (missing/renamed fields, dropped
 * positions, wrong schema version). This is an evaluator failure, not a persistence failure, so the
 * coordinator files it under the EVALUATOR health source. It extends {@link IllegalArgumentException}
 * and keeps the original message so callers and tests that assert on the contract-mismatch message
 * are unaffected.
 */
class MonitoringContractMismatchException extends IllegalArgumentException {

    MonitoringContractMismatchException(String message) {
        super(message);
    }
}
