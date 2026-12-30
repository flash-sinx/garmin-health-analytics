# Garmin Health Analytics
An early-stage Java 21 collector for the official Garmin Connect Personal API.
The source is intended for individual, personal, non-commercial health analytics.
Never use this repository to host or publish personal measurements, API keys or tokens.

## Quick start
1. Create an API key at https://connect.garmin.com/app/settings/personalApiToken.
2. Keep the key in your environment or secret manager, never in a README, code, or Git.
3. Run synthetic tests: `java src/GarminFetch.java --self-test`.
4. With GARMIN_API_KEY securely set in your process environment, run `java src/GarminFetch.java`.
5. Optional environment variables: GARMIN_TIME_ZONE (IANA timezone), GARMIN_START_DATE,
   GARMIN_END_DATE (ISO calendar dates, maximum 366 days in one run).
6. Output is a collection of raw JSON snapshot files plus coverage.tsv. Today is partial.

## Offline analytics

Generate a descriptive report from a directory of collector output or one or more ZIP snapshots:

```sh
java src/GarminAnalytics.java --self-test
java src/GarminAnalytics.java --output analytics-output snapshot-one.zip snapshot-two.zip
```

Optional `--from YYYY-MM-DD` and `--to YYYY-MM-DD` select completed dates. Outputs
are `daily.csv` (normalized metrics; empty cells mean missing values) and `summary.md`
(coverage, means, medians, ranges, recent-vs-prior comparison and exploratory correlations).
Never commit these outputs or source archives. The calculator prefers a later completed
snapshot over an incomplete one, keeps previously valid values when a later snapshot
has nulls, and conservatively excludes the newest date of each snapshot until a later
snapshot covers that date. This can omit a fully completed final day in a manually
requested historical range. Baseline comparisons require ≥4 recent and ≥14 prior valid
days; Pearson correlations require ≥14 paired days. These are minimum data-quality
gates, not statistical significance or medical thresholds. Uncategorized stress time
is only a heuristic for possible data gaps; it is not confirmed watch-wear duration.

## Status and limitations
This is a starter, not a medical device or completed analytics dashboard. The collector
queries sleep, HRV, wellness summary, steps, stress, Body Battery and VO2 max in up to
28-day chunks. Missing data is not zero. Offline analytics deduplicates supported metrics by date and excludes partial days.
A private live collection and offline report were validated; individual device/data
coverage varies. Activity ingestion, sleep timing analysis, long-term storage and richer
anomaly detection are subsequent features. Public CI runs synthetic tests only.

## Contributing
Open an issue or pull request with code changes and synthetic tests. Never attach actual
health data, location data, account identifiers, API keys, tokens, or private logs.
Review Garmin's terms and API documentation before deploying.
- Official setup: https://developer.garmin.com/gc-developer-program/personal/personal-api/
- Official FAQ: https://developer.garmin.com/gc-developer-program/personal/personal-faq/
- Swagger: https://developer.garmin.com/gc-developer-program/personal/swagger-docs/

## Offline dashboard

Generate a private, self-contained dashboard after normalization:

```sh
java src/GarminDashboard.java analytics-output/daily.csv dashboard-output/garmin-dashboard.html
```

Open the HTML file locally. It contains the selected personal measurements and makes no external network requests. Do not commit, publish or share generated dashboards. Date filters, sleep timing, rolling averages, and recovery scatterplots are interactive. The descriptive baseline band uses the middle 50% of valid observations in the 28 days before the selected date range (minimum 14). Pearson correlations are suppressed below 14 valid pairs. Sleep local clock values are expressed as hours after noon to keep evening and post-midnight times adjacent; shift work may cross this anchor. Dashboard rendering is also supported from multiple archived snapshots by passing them to GarminAnalytics first.
