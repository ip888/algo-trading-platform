# Earnings coverage and operation

## What is implemented

The calendar distinguishes BLACKOUT, CLEAR and UNKNOWN. Coverage status is FRESH,
STALE, UNCONFIGURED, UNAVAILABLE, UNCOVERED or OUTSIDE_COVERAGE. An absent ticker,
failed provider call, rate-limit JSON, malformed CSV or expired snapshot never
becomes a verified empty calendar. Last known positive events survive a failed
refresh and still cause a blackout. Freshness uses the source generation time,
not the time an old file happened to be read.

A date-only announcement covers the entire America/New_York calendar day plus
the configured hours before/after. This intentionally includes after-hours and
uses real DST boundaries, rather than treating midnight as the announcement time.

The default unknown-entry policy is OBSERVE. It reports unknown coverage and
preserves the existing entry behavior and independent event-gap/EOD controls.
Set EARNINGS_UNKNOWN_POLICY=BLOCK explicitly to reject entries without verified
coverage. Invalid policy names reject configuration. No policy converts UNKNOWN
to CLEAR. Strict mode can prevent all uncovered tickers from entering; do not
enable it before verifying useful watchlist coverage, including ETFs and the
past portion of an after-event window.

## Official provider

Alpha Vantage documents EARNINGS_CALENDAR as expected future company reports in
the next 3, 6 or 12 months. Omitting symbol returns the full CSV calendar. The
implementation requests one 3-month batch per TTL, not one call per ticker,
uses the existing ALPHA_VANTAGE_API_KEY, refuses redirects, limits the body to
8 MiB while receiving and cancels calls that do not finish within 20 seconds.
Errors share a five-minute retry backoff across tickers. Quoted company names,
commas, escaped quotes and embedded newlines are parsed correctly; malformed rows
reject the whole new snapshot. Failures cannot erase a previous known event.

The upstream contract does not promise exhaustive per-ticker coverage or exact
announcement times. A missing symbol remains UNCOVERED. The future-only feed
cannot on its own prove the past portion of a post-announcement blackout window;
that becomes OUTSIDE_COVERAGE rather than an invented clear result. A current
calendar is also unsuitable for historical backtests without point-in-time data.

Official documentation:
https://www.alphavantage.co/documentation/#earnings-calendar

## Optional operator-vetted file

EARNINGS_CALENDAR_FILE may point to an operator-maintained JSON file, preferably
under persistent /data, owned by the application user with mode 0600. The file
takes precedence over the network source and must be updated atomically. The
source label is provenance only: do not put credentials or private URLs in it.
Do not populate dates by guessing or copy an empty symbol entry without checking
the issuer/exchange calendar for the declared interval.

Schema (template only; these example dates are not an earnings forecast):

    {
      "schemaVersion": 1,
      "source": "operator-vetted issuer-calendar",
      "generatedAt": "2026-12-01T13:00:00Z",
      "coverageFrom": "2026-11-29",
      "coverageThrough": "2026-12-07",
      "symbols": {
        "EXAMPLE": ["2026-12-03"],
        "XYZ": []
      }
    }

Use actual ticker symbols matching letters/digits/dot/hyphen, at most 20 chars.
All symbols in the example are placeholders, not actual coverage assertions.
An explicitly empty array asserts the operator verified no event for that symbol
through the entire declared interval. Omitted symbols remain unknown. Actual
announcement dates must lie within the coverage interval. Timestamps cannot be
over five minutes in the future; the configured cache TTL still expires old data.
Duplicate JSON keys, duplicate canonical ticker spellings, invalid dates,
symlinks, missing files and oversized input are rejected. No file is written by
the calendar service.

## Activation and remaining evidence

No live provider or local forecast was activated by this change. Current
production has no demonstrated calendar credential or vetted forecast file.
A configured and successfully tested source, watchlist coverage review and
operational refresh owner are still needed for complete live coverage. This is
an access/data-quality boundary, not a successful acceptance check. No paid
subscription or credentials were created.

The service adds deterministic tests for quoted CSV, rate-limit/failure behavior,
shared backoff, source staleness, coverage bounds, DST/date-only semantics,
local import, duplicates, policy validation, interruption and bounded bodies.
Public source/test data contain no account information or API keys.
