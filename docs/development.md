# Development workflow

AirBridge is developed from the command line in Codex. Android Studio and Visual Studio are not required for the workflow.

## Branches

- `main` contains verified milestone baselines.
- `develop` is the integration branch for the next milestone.
- Use short-lived `feature/<area>` branches for focused work, merging only after the relevant build and tests pass.

## Commits

Use imperative, scoped commit subjects such as `feat(protocol): add hello envelope` or `docs: document Android clipboard limits`. Keep each commit limited to one logical change and include tests when behavior changes.

## Required toolchains

- Android: JDK 17, Android SDK command-line tools, platform tools (ADB), and Gradle wrapper.
- Windows: .NET SDK and Windows App SDK / Windows build tools appropriate to the chosen WinUI implementation.

The project must not claim hardware connectivity until it has been built and tested against the actual Android phone and Windows Bluetooth adapter.
