package com.jmj.trade.monitoring;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Pure, publication-lag-aware freshness helpers. No Spring, no I/O, so the tricky calendar rules
 * (FRED business-day lag, H.10 FX weekly lag, market-session exemption) are unit-testable in
 * isolation and cannot silently drift with wiring changes.
 */
final class MonitoringHealthFreshness {

    /** FRED H.10 FX series publish with a long lag and gaps; judge them on calendar days. */
    static final java.util.Set<String> FX_H10_METRICS =
            java.util.Set.of("fx.usd_jpy", "fx.usd_krw", "fx.broad_dollar_index");

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private MonitoringHealthFreshness() {
    }

    /**
     * Whether a broker (market-session-only) source should be evaluated for freshness this cycle.
     * A source outside the regular session, on a holiday, or with no connection is never STALE;
     * a calendar lookup that fails during a potential session is a real signal (expired token,
     * provider outage), not a licence to go silent.
     */
    static SessionApplicability classifyBrokerSession(
            boolean hasConnection,
            boolean hasMarketData,
            boolean potentialRegularSession,
            Boolean calendarOpen
    ) {
        if (!hasConnection || !hasMarketData) {
            return SessionApplicability.NOT_APPLICABLE;
        }
        if (!potentialRegularSession) {
            return SessionApplicability.EXEMPT;
        }
        if (calendarOpen == null) {
            return SessionApplicability.CALENDAR_UNAVAILABLE;
        }
        return calendarOpen ? SessionApplicability.ACTIVE : SessionApplicability.EXEMPT;
    }

    /** Freshness of a single FRED series given its latest observation instant. */
    static MonitoringHealthState fredSeriesState(
            String metric,
            Instant latestAsOf,
            Instant now,
            int dailyMaxBusinessDays,
            int fxMaxCalendarDays
    ) {
        if (latestAsOf == null) {
            return MonitoringHealthState.STALE;
        }
        if (latestAsOf.isAfter(now)) {
            return MonitoringHealthState.HEALTHY;
        }
        if (FX_H10_METRICS.contains(metric)) {
            var days = Duration.between(latestAsOf, now).toDays();
            return days > fxMaxCalendarDays ? MonitoringHealthState.STALE : MonitoringHealthState.HEALTHY;
        }
        var elapsed = businessDaysBetween(dateOf(latestAsOf), dateOf(now));
        return elapsed > dailyMaxBusinessDays ? MonitoringHealthState.STALE : MonitoringHealthState.HEALTHY;
    }

    /** Whole business days (Mon-Fri) strictly after {@code from} up to and including {@code to}. */
    static long businessDaysBetween(LocalDate from, LocalDate to) {
        if (!to.isAfter(from)) {
            return 0;
        }
        var count = 0L;
        var cursor = from;
        while (cursor.isBefore(to)) {
            cursor = cursor.plusDays(1);
            var day = cursor.getDayOfWeek();
            if (day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY) {
                count++;
            }
        }
        return count;
    }

    private static LocalDate dateOf(Instant instant) {
        return instant.atZone(NEW_YORK).toLocalDate();
    }

    enum SessionApplicability {
        /** Regular session in progress: evaluate broker freshness. */
        ACTIVE,
        /** Outside the session or a closed day: broker sources are not judged stale. */
        EXEMPT,
        /** Potential session but the official calendar could not be read: a real degradation. */
        CALENDAR_UNAVAILABLE,
        /** No broker connection or no market-data adapter: source does not apply. */
        NOT_APPLICABLE
    }
}
