package com.jmj.trade.monitoring;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MonitoringHealthFreshnessTest {

    private static final Instant NOW = Instant.parse("2026-09-28T15:00:00Z"); // Monday

    @Test
    void brokerSourceOutsideSessionIsExemptAndNeverStale() {
        var applicability = MonitoringHealthFreshness.classifyBrokerSession(true, true, false, null);
        assertThat(applicability).isEqualTo(MonitoringHealthFreshness.SessionApplicability.EXEMPT);
    }

    @Test
    void brokerSourceWithoutConnectionOrAdapterIsNotApplicable() {
        assertThat(MonitoringHealthFreshness.classifyBrokerSession(false, true, true, Boolean.TRUE))
                .isEqualTo(MonitoringHealthFreshness.SessionApplicability.NOT_APPLICABLE);
        assertThat(MonitoringHealthFreshness.classifyBrokerSession(true, false, true, Boolean.TRUE))
                .isEqualTo(MonitoringHealthFreshness.SessionApplicability.NOT_APPLICABLE);
    }

    @Test
    void calendarLookupFailureDuringPotentialSessionIsADegradation() {
        assertThat(MonitoringHealthFreshness.classifyBrokerSession(true, true, true, null))
                .isEqualTo(MonitoringHealthFreshness.SessionApplicability.CALENDAR_UNAVAILABLE);
    }

    @Test
    void openCalendarDuringSessionIsActiveAndClosedIsExempt() {
        assertThat(MonitoringHealthFreshness.classifyBrokerSession(true, true, true, Boolean.TRUE))
                .isEqualTo(MonitoringHealthFreshness.SessionApplicability.ACTIVE);
        assertThat(MonitoringHealthFreshness.classifyBrokerSession(true, true, true, Boolean.FALSE))
                .isEqualTo(MonitoringHealthFreshness.SessionApplicability.EXEMPT);
    }

    @Test
    void dailyFredSeriesGoesStaleAfterFourBusinessDays() {
        // 8 calendar days earlier spans well over 4 business days.
        var stale = MonitoringHealthFreshness.fredSeriesState("rates.real_10y",
                NOW.minus(8, ChronoUnit.DAYS), NOW, 4, 12);
        assertThat(stale).isEqualTo(MonitoringHealthState.STALE);
        var fresh = MonitoringHealthFreshness.fredSeriesState("rates.real_10y",
                NOW.minus(2, ChronoUnit.DAYS), NOW, 4, 12);
        assertThat(fresh).isEqualTo(MonitoringHealthState.HEALTHY);
    }

    @Test
    void h10FxSeriesToleratesLongerPublicationLag() {
        var fresh = MonitoringHealthFreshness.fredSeriesState("fx.usd_krw",
                NOW.minus(10, ChronoUnit.DAYS), NOW, 4, 12);
        assertThat(fresh).isEqualTo(MonitoringHealthState.HEALTHY);
        var stale = MonitoringHealthFreshness.fredSeriesState("fx.usd_krw",
                NOW.minus(13, ChronoUnit.DAYS), NOW, 4, 12);
        assertThat(stale).isEqualTo(MonitoringHealthState.STALE);
    }

    @Test
    void missingObservationIsStale() {
        assertThat(MonitoringHealthFreshness.fredSeriesState("rates.real_10y", null, NOW, 4, 12))
                .isEqualTo(MonitoringHealthState.STALE);
    }
}
