from datetime import timedelta
from decimal import Decimal

from .models import WatchState, WatchlistItem


MAX_AGE = timedelta(minutes=30)
PREPARE_VOLUME = 1
CONFIRM_VOLUME = 1.25
# Hysteresis: the band that holds the current state is widened by this fraction on each edge so a
# price oscillating around a band edge does not flip state every cycle. Entering a higher state
# still uses the unwidened band; only retention of the previous state is made sticky.
HYSTERESIS_FRACTION = Decimal("0.005")


def _bounds(price_range, widen):
    if not widen:
        return price_range.min, price_range.max
    return (
        price_range.min * (Decimal(1) - HYSTERESIS_FRACTION),
        price_range.max * (Decimal(1) + HYSTERESIS_FRACTION),
    )


def evaluate_watchlist(items: list[WatchlistItem], as_of) -> list[dict]:
    result = []
    for item in items:
        previous = item.status.value
        missing = [
            name for name, value in (
                ("price", item.price), ("volumeMultiple", item.volume_multiple),
                ("relativeStrength", item.relative_strength), ("source", item.source),
                ("asOf", item.as_of), ("collectedAt", item.collected_at),
            ) if value is None or value == ""
        ]
        fresh = (
            item.as_of is not None
            and item.collected_at is not None
            and item.as_of <= as_of
            and item.collected_at <= as_of
            and as_of - item.as_of <= MAX_AGE
        )
        if not fresh and not missing:
            missing.append("price.stale")
        state = previous
        evidence = []
        if not missing:
            levels = item.levels
            widen_confirm = previous == WatchState.ACTION_CANDIDATE.value
            widen_prepare = previous == WatchState.PREPARE.value
            confirm_min, confirm_max = _bounds(levels.confirm, widen_confirm)
            prepare_min, prepare_max = _bounds(levels.prepare, widen_prepare)
            pullback_min, pullback_max = _bounds(levels.pullback, widen_prepare)
            if previous != WatchState.INVALIDATED.value:
                if item.price <= levels.invalidate.max:
                    state = WatchState.INVALIDATED.value
                    evidence.append({
                        "condition": "price_at_or_below_invalidation_band",
                        "price": item.price,
                        "invalidationMax": levels.invalidate.max,
                    })
                elif (
                    confirm_min <= item.price <= confirm_max
                    and item.volume_multiple >= CONFIRM_VOLUME
                    and item.relative_strength > 0
                ):
                    state = WatchState.ACTION_CANDIDATE.value
                    evidence.append({"condition": "confirm_price_volume_relative_strength"})
                elif (
                    (prepare_min <= item.price <= prepare_max
                     or pullback_min <= item.price <= pullback_max)
                    and item.volume_multiple >= PREPARE_VOLUME
                    and item.relative_strength > 0
                ):
                    state = WatchState.PREPARE.value
                    evidence.append({"condition": "prepare_or_pullback_price_volume_relative_strength"})
                else:
                    state = WatchState.WATCH.value
                    evidence.append({"condition": "joint_gate_not_met"})
            if item.source and item.as_of:
                evidence.append({
                    "source": item.source,
                    "asOf": item.as_of,
                    "collectedAt": item.collected_at,
                    "price": item.price,
                    "volumeMultiple": item.volume_multiple,
                    "relativeStrength": item.relative_strength,
                })
        result.append({
            "symbol": item.symbol,
            "previousState": previous,
            "state": state,
            "changed": state != previous,
            "evidence": evidence,
            "unknownFields": missing,
            "asOf": item.as_of,
        })
    return result
