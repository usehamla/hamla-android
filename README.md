# Hamla for Android

Push from [Hamla](https://hamla.io)'s campaigns to your Android app, with
pictures and buttons. Every tap opens the app and is counted. The SDK also
reports screens and events, and says who is signed in, so Hamla can reach the
right person at the right moment.

```kotlin
// build.gradle.kts (Maven Central)
dependencies { implementation("io.hamla:hamla:0.1.1") }
```

```kotlin
import io.hamla.sdk.Hamla

Hamla.init(this, "<businessId>")                    // in Application.onCreate
Hamla.identify(userId = user.id, email = user.email) // after sign-in
Hamla.requestPushPermission(activity)               // when the person sees why
Hamla.track("booked", mapOf("service" to "Haircut"))
Log.i("Hamla", Hamla.doctor().toString())           // what is missing, and the fix
```

Each Activity is reported as a screen with no code. A screen a push should open
takes one line: `Hamla.screen("Product", "yourapp://item/42")`.

**Full setup:** [AGENTS.md](AGENTS.md). It covers Firebase Cloud Messaging,
apps that already have a messaging service, the status-bar icon, saving a
send-only Firebase key in Hamla, and the check at the end. A person or a coding
agent can follow it step by step.

| | |
|---|---|
| Requires | minSdk 21, Firebase Cloud Messaging |
| Artifact | `io.hamla:hamla` on Maven Central |
| iOS, Flutter | [hamla-ios](https://github.com/usehamla/hamla-ios), [hamla-flutter](https://github.com/usehamla/hamla-flutter) |
| License | Apache-2.0 |
