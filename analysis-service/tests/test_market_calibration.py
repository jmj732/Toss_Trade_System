"""P0-4 market-risk calibration + watchlist hysteresis, exercised through the real evaluator."""
import asyncio
from datetime import datetime, timedelta, timezone
from decimal import Decimal

import httpx

from app.main import app
from app.monitoring.models import WatchlistItem
from app.monitoring.watchlist import evaluate_watchlist


FRIDAY = datetime(2026, 9, 25, 21, tzinfo=timezone.utc)          # not a month/quarter boundary
QUARTER_END = datetime(2026, 9, 30, 16, tzinfo=timezone.utc)      # last business day of Q3 (NY)
MONDAY = datetime(2026, 9, 28, 14, tzinfo=timezone.utc)          # US session Monday


def _bdays_ending(end_date, count):
    out, day = [], end_date
    while len(out) < count:
        if day.weekday() < 5:
            out.append(day)
        day -= timedelta(days=1)
    return list(reversed(out))


def series(metric, values, *, unit="ratio", cadence="DAILY", source="SYNTH", as_of=FRIDAY, lag_days=0):
    if cadence == "DAILY":
        end = (as_of - timedelta(days=lag_days))
        dates = _bdays_ending(end, len(values))
    else:
        step = 7 if cadence == "WEEKLY" else 30
        dates = [as_of - timedelta(days=step * (len(values) - i - 1)) for i in range(len(values))]
    points = []
    for date, value in zip(dates, values):
        ts = date.isoformat()
        points.append({"value": None if value is None else str(value), "asOf": ts, "collectedAt": ts})
    return {"metric": metric, "unit": unit, "source": source, "cadence": cadence, "points": points}


def ramp(base, delta, k, n=25):
    vals = [Decimal(str(base))] * n
    for i in range(k):
        vals[n - k + i] = Decimal(str(base)) + Decimal(str(delta)) * Decimal(i + 1) / Decimal(k)
    return vals


def rel(base, pct, k, n=25):
    return ramp(base, Decimal(str(base)) * Decimal(str(pct)), k, n)


def flat(base, n=25):
    return [Decimal(str(base))] * n


def request(payload):
    async def call():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://analysis.test") as client:
            return await client.post("/internal/v1/monitoring/evaluations", json=payload)
    return asyncio.run(call())


def run(series_data, *, as_of=FRIDAY, shocks=None, shock_coverage_complete=False, incidents=None):
    payload = {
        "requestId": "11111111-1111-4111-8111-111111111111",
        "schemaVersion": "1",
        "asOf": as_of.isoformat(),
        "market": {
            "series": series_data,
            "shocks": shocks or [],
            "shockCoverageComplete": shock_coverage_complete,
            "incidents": incidents or [],
        },
        "portfolio": {"positions": [], "riskPolicy": {"maxConcentration": "0.50"}},
        "events": [],
        "watchlist": [],
    }
    result = request(payload)
    assert result.status_code == 200, result.text
    return result.json()["market"]


def baseline(as_of=FRIDAY):
    return {
        "rates.real_10y": series("rates.real_10y", flat(1.8), unit="percent", as_of=as_of),
        "credit.hy_oas": series("credit.hy_oas", flat(300), unit="bps", as_of=as_of),
        "credit.ig_oas": series("credit.ig_oas", flat(90), unit="bps", as_of=as_of),
        "funding.sofr": series("funding.sofr", flat("4.30"), unit="percent", as_of=as_of),
        "funding.fed_funds": series("funding.fed_funds", flat("4.33"), unit="percent", as_of=as_of),
        "fx.usd_jpy": series("fx.usd_jpy", flat(148), unit="jpy_per_usd", as_of=as_of),
        "equity.rsp_spy": series("equity.rsp_spy", flat("0.30"), as_of=as_of),
        "equity.iwm_spy": series("equity.iwm_spy", flat("0.36"), as_of=as_of),
        "equity.soxx_spy": series("equity.soxx_spy", flat("0.40"), as_of=as_of),
    }


def resolve(overrides, as_of=FRIDAY):
    data = baseline(as_of)
    data.update(overrides)
    return list(data.values())


SUPPORTIVE_BUFFERS = [
    series("buffers.eps_revisions_3m", [Decimal("0.05")], as_of=QUARTER_END),
    series("buffers.repo_stability", [Decimal("0.95")], as_of=QUARTER_END),
    series("buffers.bank_capital_ratio", [Decimal("13")], as_of=QUARTER_END),
]


# --- Characterization (already pass today) -----------------------------------

def test_scenario_A_real_rate_surge_plus_breadth_is_early_warning():
    market = run(resolve({
        "rates.real_10y": series("rates.real_10y", ramp("1.9", "0.45", 10), unit="percent"),
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.035", 10)),
    }))
    assert market["state"] == "EARLY_WARNING"


def test_scenario_B_adds_credit_stress_reaches_risk_transition():
    market = run(resolve({
        "rates.real_10y": series("rates.real_10y", ramp("1.9", "0.45", 10), unit="percent"),
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.035", 10)),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 60, 5), unit="bps"),
    }))
    assert market["state"] == "RISK_TRANSITION"


def test_scenario_C_hy_ig_contagion_and_leadership_collapse_is_strong_risk_off():
    market = run(resolve({
        "rates.real_10y": series("rates.real_10y", ramp("1.9", "0.45", 10), unit="percent"),
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.035", 10)),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 120, 10), unit="bps"),
        "credit.ig_oas": series("credit.ig_oas", ramp(90, 45, 10), unit="bps"),
        "equity.soxx_spy": series("equity.soxx_spy", rel("0.40", "-0.09", 10)),
    }))
    assert market["state"] == "STRONG_RISK_OFF"


def test_scenario_E_nominal_yield_breakout_alone_is_normal():
    market = run(resolve({
        "rates.nominal_10y": series("rates.nominal_10y", ramp("5.1", "0.45", 10), unit="percent"),
    }))
    assert market["state"] == "NORMAL"


def test_scenario_E_prime_real_yield_rising_without_contagion_is_normal():
    market = run(resolve({
        "rates.nominal_10y": series("rates.nominal_10y", ramp("5.1", "0.45", 10), unit="percent"),
        "rates.real_10y": series("rates.real_10y", ramp("2.4", "0.3", 10), unit="percent"),
    }))
    assert market["state"] == "NORMAL"


# --- Red-first calibration fixes ---------------------------------------------

def test_scenario_D_funding_and_credit_stress_reaches_p0_systemic():
    market = run(resolve({
        "funding.sofr": series("funding.sofr", ramp("4.30", "0.35", 5), unit="percent"),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 150, 5), unit="bps"),
        "credit.ig_oas": series("credit.ig_oas", ramp(90, 60, 5), unit="bps"),
    }))
    assert market["state"] == "P0_SYSTEMIC"
    assert market["contagion"]["FUNDING"]["status"] == "STRESS"
    assert market["contagion"]["CREDIT"]["status"] == "STRESS"


def test_scenario_F_quarter_end_sofr_spike_is_not_strong_risk_off():
    market = run(
        resolve({
            "funding.sofr": series("funding.sofr", ramp("4.30", "0.12", 2), unit="percent", as_of=QUARTER_END),
            "equity.iwm_spy": series("equity.iwm_spy", rel("0.36", "-0.025", 5), as_of=QUARTER_END),
            "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.025", 5), as_of=QUARTER_END),
        }, as_of=QUARTER_END) + SUPPORTIVE_BUFFERS,
        as_of=QUARTER_END,
    )
    assert market["state"] in {"NORMAL", "EARLY_WARNING"}
    assert market["calendarAdjusted"] is True
    assert market["contagion"]["FUNDING"]["status"] != "STRESS"


def test_month_end_sofr_persisted_with_only_credit_corroboration_is_not_p0():
    # In the calendar window, credit adversity must NOT corroborate a SOFR-spread spike into P0.
    sofr_step = [Decimal("4.30")] * 22 + [Decimal("4.40")] * 3  # +10bp persisted over the last 2 obs
    market = run(resolve({
        "funding.sofr": series("funding.sofr", sofr_step, unit="percent", as_of=QUARTER_END),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 45, 5), unit="bps", as_of=QUARTER_END),
    }, as_of=QUARTER_END), as_of=QUARTER_END)
    assert market["contagion"]["FUNDING"]["status"] == "STRESS"
    assert market["contagion"]["CREDIT"]["status"] == "STRESS"
    assert market["state"] != "P0_SYSTEMIC"
    assert market["state"] == "RISK_TRANSITION"


def test_in_window_sofr_corroborated_by_funding_metric_can_reach_p0():
    sofr_step = [Decimal("4.30")] * 22 + [Decimal("4.40")] * 3
    market = run(resolve({
        "funding.sofr": series("funding.sofr", sofr_step, unit="percent", as_of=QUARTER_END),
        "funding.repo_stress": series("funding.repo_stress", ramp(0, 25, 5), unit="bps", as_of=QUARTER_END),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 45, 5), unit="bps", as_of=QUARTER_END),
    }, as_of=QUARTER_END), as_of=QUARTER_END)
    assert market["state"] == "P0_SYSTEMIC"


def test_scenario_G_with_supportive_buffers_holds_risk_transition_floor():
    market = run(resolve({
        "fx.usd_jpy": series("fx.usd_jpy", rel(148, "-0.08", 10), unit="jpy_per_usd"),
        "equity.soxx_spy": series("equity.soxx_spy", rel("0.40", "-0.10", 10)),
        "equity.iwm_spy": series("equity.iwm_spy", rel("0.36", "-0.05", 10)),
        "buffers.eps_revisions_3m": series("buffers.eps_revisions_3m", [Decimal("0.05")]),
        "buffers.repo_stability": series("buffers.repo_stability", [Decimal("0.95")]),
        "buffers.bank_capital_ratio": series("buffers.bank_capital_ratio", [Decimal("13")]),
    }))
    assert market["buffers"]["status"] == "SUPPORTIVE"
    assert market["state"] in {"RISK_TRANSITION", "STRONG_RISK_OFF", "P0_SYSTEMIC"}


def test_scenario_H_with_supportive_buffers_holds_risk_transition_floor():
    market = run(resolve({
        "equity.spy": series("equity.spy", rel(500, "-0.12", 10), unit="usd"),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 30, 10), unit="bps"),
        "buffers.eps_revisions_3m": series("buffers.eps_revisions_3m", [Decimal("0.05")]),
        "buffers.repo_stability": series("buffers.repo_stability", [Decimal("0.95")]),
        "buffers.bank_capital_ratio": series("buffers.bank_capital_ratio", [Decimal("13")]),
    }))
    assert market["buffers"]["status"] == "SUPPORTIVE"
    assert market["state"] in {"RISK_TRANSITION", "STRONG_RISK_OFF", "P0_SYSTEMIC"}


def test_scenario_G_yen_carry_unwind_reaches_risk_transition():
    market = run(resolve({
        "fx.usd_jpy": series("fx.usd_jpy", rel(148, "-0.08", 10), unit="jpy_per_usd"),
        "equity.soxx_spy": series("equity.soxx_spy", rel("0.40", "-0.10", 10)),
        "equity.iwm_spy": series("equity.iwm_spy", rel("0.36", "-0.05", 10)),
    }))
    assert market["state"] in {"RISK_TRANSITION", "STRONG_RISK_OFF", "P0_SYSTEMIC"}
    assert market["contagion"]["FX"]["status"] == "STRESS"


def test_scenario_G_fxy_only_carry_unwind_reaches_risk_transition():
    market = run(resolve({
        "fx.fxy": series("fx.fxy", rel(100, "0.08", 10), unit="usd"),
        "equity.soxx_spy": series("equity.soxx_spy", rel("0.40", "-0.10", 10)),
    }))
    assert market["contagion"]["FX"]["status"] == "STRESS"
    assert market["state"] in {"RISK_TRANSITION", "STRONG_RISK_OFF", "P0_SYSTEMIC"}


def test_scenario_H_absolute_broad_damage_alone_reaches_risk_transition():
    market = run(resolve({
        "equity.spy": series("equity.spy", rel(500, "-0.12", 10), unit="usd"),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 30, 10), unit="bps"),
    }))
    assert market["state"] in {"RISK_TRANSITION", "STRONG_RISK_OFF", "P0_SYSTEMIC"}
    assert market["contagion"]["EQUITY"]["status"] == "STRESS"


def test_single_day_sofr_spike_does_not_create_funding_stress():
    # k=1 spike outside any calendar window: the prior observation did not breach, so the SOFR
    # spread is capped at WARN and funding+credit cannot reach P0 on a one-day print.
    market = run(resolve({
        "funding.sofr": series("funding.sofr", ramp("4.30", "0.35", 1), unit="percent"),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 150, 5), unit="bps"),
    }))
    assert market["contagion"]["FUNDING"]["status"] != "STRESS"
    assert market["state"] != "P0_SYSTEMIC"


def test_two_correlated_leadership_warns_are_not_equity_stress():
    market = run(resolve({
        "equity.iwm_spy": series("equity.iwm_spy", rel("0.36", "-0.025", 5)),
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.025", 5)),
    }))
    assert market["contagion"]["EQUITY"]["status"] == "WARN"


# --- Freshness ---------------------------------------------------------------

def test_fx_publication_lag_series_ten_days_old_is_usable():
    market = run([series("fx.usd_jpy", rel(148, "-0.08", 10), unit="jpy_per_usd", lag_days=10)])
    assert market["contagion"]["FX"]["status"] in {"WARN", "STRESS"}


def test_fx_publication_lag_series_twenty_days_old_is_unknown():
    market = run([series("fx.usd_jpy", rel(148, "-0.08", 10), unit="jpy_per_usd", lag_days=20)])
    assert market["contagion"]["FX"]["status"] == "UNKNOWN"


def test_monday_daily_series_from_previous_thursday_is_fresh():
    # Thursday 00:00Z observation checked Monday 14:00Z is 4d14h old: rejected by a 4-calendar-day
    # rule, accepted by the business-day rule (2 business days: Fri, Mon).
    thursday = datetime(2026, 9, 24, tzinfo=timezone.utc)
    market = run([series("credit.hy_oas", ramp(300, 60, 5), unit="bps", as_of=thursday)], as_of=MONDAY)
    assert market["contagion"]["CREDIT"]["status"] in {"WARN", "STRESS"}


def test_six_business_day_old_daily_series_is_stale():
    market = run([series("credit.hy_oas", ramp(300, 60, 5), unit="bps", lag_days=8)])
    assert market["contagion"]["CREDIT"]["status"] == "UNKNOWN"


# --- Vulnerability recalibration ---------------------------------------------

def test_tiny_real_yield_drift_is_not_worsening():
    market = run(resolve({
        "rates.real_10y": series("rates.real_10y", ramp("2.85", "0.03", 10), unit="percent"),
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.035", 10)),
    }))
    assert market["vulnerability"]["worsening"] is False
    assert market["state"] == "NORMAL"


# --- Shock consumption -------------------------------------------------------

def _shock(category="GROWTH", severity="STRESS", as_of=FRIDAY):
    return {"category": category, "severity": severity, "evidence": "acute growth shock",
            "source": "GOVERNMENT", "asOf": as_of.isoformat()}


def test_stress_shock_alone_does_not_raise_state():
    market = run(resolve({}), shocks=[_shock()])
    assert market["shock"]["status"] == "STRESS"
    assert market["state"] == "NORMAL"


def test_stress_shock_with_one_adverse_axis_raises_early_warning():
    market = run(resolve({
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.035", 10)),
    }), shocks=[_shock()])
    assert market["contagion"]["EQUITY"]["status"] in {"WARN", "STRESS"}
    assert market["state"] == "EARLY_WARNING"


# --- Buffer de-escalation ----------------------------------------------------

def test_supportive_buffers_never_deescalate_p0_systemic():
    market = run(resolve({
        "funding.sofr": series("funding.sofr", ramp("4.30", "0.35", 5), unit="percent"),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 150, 5), unit="bps"),
        "credit.ig_oas": series("credit.ig_oas", ramp(90, 60, 5), unit="bps"),
        "buffers.eps_revisions_3m": series("buffers.eps_revisions_3m", [Decimal("0.05")]),
        "buffers.repo_stability": series("buffers.repo_stability", [Decimal("0.95")]),
        "buffers.bank_capital_ratio": series("buffers.bank_capital_ratio", [Decimal("13")]),
    }))
    assert market["buffers"]["status"] == "SUPPORTIVE"
    assert market["state"] == "P0_SYSTEMIC"


def test_supportive_buffers_deescalate_risk_transition_one_level():
    market = run(resolve({
        "rates.real_10y": series("rates.real_10y", ramp("1.9", "0.45", 10), unit="percent"),
        "equity.rsp_spy": series("equity.rsp_spy", rel("0.30", "-0.035", 10)),
        "credit.hy_oas": series("credit.hy_oas", ramp(300, 60, 5), unit="bps"),
        "buffers.eps_revisions_3m": series("buffers.eps_revisions_3m", [Decimal("0.05")]),
        "buffers.repo_stability": series("buffers.repo_stability", [Decimal("0.95")]),
        "buffers.bank_capital_ratio": series("buffers.bank_capital_ratio", [Decimal("13")]),
    }))
    assert market["buffers"]["status"] == "SUPPORTIVE"
    assert market["state"] == "EARLY_WARNING"
    assert market["bufferAdjustment"]["from"] == "RISK_TRANSITION"


# --- Watchlist hysteresis ----------------------------------------------------

def test_watchlist_band_edge_oscillation_does_not_flip_state():
    levels = {"prepare": {"min": "100", "max": "105"}, "confirm": {"min": "106", "max": "110"},
              "pullback": {"min": "95", "max": "98"}, "invalidate": {"min": "80", "max": "90"}}
    state = "WATCH"
    changes = 0
    for price in ["99.8", "100.1", "99.9", "100.2", "99.8", "100.1", "99.95", "100.05"]:
        item = WatchlistItem.model_validate({
            "symbol": "XYZ", "status": state, "levels": levels, "price": price,
            "volumeMultiple": "1.1", "relativeStrength": "0.01", "source": "Q",
            "asOf": FRIDAY.isoformat(), "collectedAt": FRIDAY.isoformat()})
        out = evaluate_watchlist([item], FRIDAY)[0]
        changes += out["changed"]
        state = out["state"]
    assert changes <= 1
