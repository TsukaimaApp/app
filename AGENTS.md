# Notes for coding agents

Tsukaima is an Android client for Hermes Agent: Kotlin, Jetpack Compose, coroutines and `StateFlow`, OkHttp and
kotlinx.serialization. Main code is under `app/src/main/kotlin/app/tsukaima`, tests under
`app/src/test/kotlin/app/tsukaima` in the same packages.

## Check a change

```bash
export ANDROID_HOME=$HOME/android-sdk
./gradlew assembleDebug lintDebug testDebugUnitTest
```

Use debug variants for verification; releases follow [`docs/building.md`](docs/building.md). Lint settings are in
`app/lint.xml`. There is no detekt or ktlint.

## Conventions

- **KDoc explains why.** Classes and non-obvious members carry a KDoc that states the rule in plain words, names the
  wire fields in backticks and gives the Hermes source it follows where there is one.
- **UI strings are Kotlin literals** in the composables, not Android string resources.
- **Colours, type, shapes, spacing and motion come from the theme tokens** in `ui/theme` (`Color.kt`, `Type.kt`,
  `Shape.kt`, `Dimens.kt`, `Motion.kt`).
- **Tests are JUnit4 with sentence names** (`aCircleSendsThatPartAtOnce`), kotlinx-coroutines-test for coroutines
  and hand-written fakes. No mocking library.
- **State machines** follow [`docs/state-machines.md`](docs/state-machines.md): the `Step` type, the
  `State machine:` KDoc marker, transition-table tests and the catalogue. Find the marked ones with
  `rg 'State machine:' app/src/main`.

## More

- [`docs/protocol/README.md`](docs/protocol/README.md): the Hermes auth, WebSocket RPC and REST endpoints.
- [`docs/voice.md`](docs/voice.md): voice mode, live voice and the assistant sheet.
- [`docs/superpowers/2026-10-20-build-rulings.md`](docs/superpowers/2026-10-20-build-rulings.md): past decisions.
