# Player presence visibility contract

This document is the source of truth for Velocity SVSync filtering used by
`!p` and public player counts.

| SVSync condition | Player list/count |
| --- | --- |
| SVSync not installed | Legacy visible behavior |
| API unavailable at acquisition | Fail closed |
| `PUBLIC` | Include |
| `HIDDEN` | Exclude |
| `UNKNOWN`, last known `PUBLIC` | Include |
| `UNKNOWN`, last known `HIDDEN` | Exclude |
| `UNKNOWN`, no previous state, API healthy | Legacy visible fallback |

The unknown-state fallback is intentional: a normal player whose Paper state
has not arrived must not disappear from `!p` or be deducted from the count.
Once SVSync reports `HIDDEN`, the player is filtered immediately. Keep this
policy centralized in `LunaBridgeVelocityPlugin.shouldListPlayer` and preserve
its state-matrix regression test in `VelocitySettingsTest`.

Join and server-switch notices wait briefly for SVSync state, then use the same
last-known or legacy fallback. Quit visibility uses the last known state when
SVSync has already cleared the runtime entry on disconnect. API acquisition
failure remains fail-closed for both lists and notices.

The per-player notification opt-out (`lunabridge.notifications.toggle`) only
controls automatic Discord notices. It does not change player-list visibility.
