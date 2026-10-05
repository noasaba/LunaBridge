# Testing

The deterministic test suite covers:

- Frozen API v1 compilation and record construction;
- API major, exact runtime role, and required capability validation;
- `MINECRAFT`-only observer relay policy;
- bounded receipt eviction and TTL behavior without new-message starvation;
- fan-out preservation when multiple Discord channels map to one LunaChat channel;
- `doctor` classification for every LunaChat network state;
- Discord mention suppression, Minecraft legacy formatting removal, Unicode preservation, and surrogate-safe 2,000-character handling;
- token-file precedence, sequential non-destructive migration through schema 7, generation backups, stable-ID and source-language setup persistence, and external-publish setup refusal;
- automatic source-language detection input filtering (URLs and Discord mentions), explicit-language override, and safe unknown-language fallback;
- API 1.3 accepted-message context observer preference, legacy observer fallback, Japanese target selection, and Japanize placeholder separation;
- terminal external publish result handling and bounded retry infrastructure;
- Paper plugin metadata and Velocity generated metadata.

Run:

```text
./gradlew clean test assemble --rerun-tasks
```

The build uses the provided `lunachat-api-1.2.0.jar` when passed with `-PlunaChatApiJar=...`; otherwise it uses a built API artifact from a sibling LunaChat checkout when available, then resolves the formal Maven coordinate. SVSync follows the same explicit/sibling/Maven fallback pattern. Live Paper, Velocity, LunaChat, and Discord process tests require disposable servers and credentials and are not run by this repository test task.
