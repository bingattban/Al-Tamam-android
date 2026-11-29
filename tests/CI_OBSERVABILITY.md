# CI phases 112–114 (batch 1 of 6)

112: enable Python 3.12 unittest duration reporting in observed CI only; existing discovery and assertions unchanged. Label direct Kotlin JVM execution timing while retaining original markers. Standalone scripts retain their script-level timings; device checks retain existing per-group timing.
113: sample runner-wide CPU and available memory while original commands execute once. Not application RSS; no process arguments, secrets or cached results. Unavailable readings remain null. Preserve child exit status.
114: record historical successful main run 46311654782 (452 seconds). Collect at least three successful manual runs on the same source, matching runner image, SDK revisions, Gradle profile and cache conditions. Export complete job logs and run python3 tests/ci_compare_observations.py LOG1 LOG2 ... . Independently verify full workflow success and matching cache/SDK/Gradle modes using CI_TIMING_JSON and logs. Compare command medians separately from queue/setup/transfer and total wall time. No controlled baseline or speedup claimed yet.

No app source, security, schema, APK signing, test inventory or publication gate changes. The PR and post-merge acceptance workflow remain mandatory.
