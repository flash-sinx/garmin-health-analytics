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

## Status and limitations
This is a starter, not a medical device or completed analytics dashboard. The collector
queries sleep, HRV, wellness summary, steps, stress, Body Battery and VO2 max in up to
28-day chunks. Missing data is not zero. Overlapping snapshots must be deduplicated by
metric and calendar date downstream. No live account validation has been performed.
Historical availability, actual fields and API response formats must be checked on a live
private run. Activity ingestion, long-term retention, field normalisation and weekly
reports are subsequent features. Public CI runs synthetic fixtures only.

## Contributing
Open an issue or pull request with code changes and synthetic tests. Never attach actual
health data, location data, account identifiers, API keys, tokens, or private logs.
Review Garmin's terms and API documentation before deploying.
- Official setup: https://developer.garmin.com/gc-developer-program/personal/personal-api/
- Official FAQ: https://developer.garmin.com/gc-developer-program/personal/personal-faq/
- Swagger: https://developer.garmin.com/gc-developer-program/personal/swagger-docs/
