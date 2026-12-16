# Adding Hamla to an iOS or Android app

For the developer of the app, or their coding agent. Follow the steps in order.
Each one ends with a check, and `Hamla.doctor()` tells you what is still missing
and the exact fix for it.

**What this gives the business:** Hamla's campaigns can send push to the
people who use the app, open a link when someone taps, and count each tap.
Events the app reports (`signed_up`, `booked`, anything else) can start
campaigns. The SDK talks only to Hamla's public SDK endpoints, the same ones
the website SDK uses.

**What you need:**

- The business id. Ask the owner, or have them ask Hamla "what is my business id?".
- A secret API key (`sk_live_…`), used only from your terminal in step 2.
  The owner creates it in Hamla under Settings → General → API keys. It never
  goes into the app.

## 1. Add the SDK

### iOS (Swift Package Manager, iOS 13+)

In Xcode: File → Add Package Dependencies → `https://github.com/usehamla/hamla-ios`. Pick two products:

- `Hamla` for the app target.
- `HamlaNotificationService` for a Notification Service Extension target.
  This is what shows pictures and buttons. Create the target in Xcode with
  File → New → Target → Notification Service Extension.

In the app target, open Signing & Capabilities and add **Push Notifications**.

In `AppDelegate`:

```swift
import Hamla

func application(_ application: UIApplication,
                 didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
    Hamla.start(businessId: "<businessId>")
    return true
}

func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
    Hamla.setPushToken(deviceToken)
}
```

SwiftUI apps add an `AppDelegate` with `@UIApplicationDelegateAdaptor`.

In the extension's `NotificationService.swift`, replace the generated class with:

```swift
import HamlaNotificationService
class NotificationService: HamlaNotificationServiceExtension {}
```

If the app already sets `UNUserNotificationCenter.current().delegate`,
set it **before** `Hamla.start` and Hamla passes through every push that is
not its own. If the app sets it later, call Hamla first in that delegate:

```swift
func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse,
                            withCompletionHandler done: @escaping () -> Void) {
    if Hamla.handle(r) { return done() }
    // the app's own handling
}

func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                            withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
    if let options = Hamla.presentationOptions(for: n) { return done(options) }
    // the app's own handling
}
```

### Android (minSdk 21)

The app needs Firebase Cloud Messaging: `google-services.json` in `app/` and
the `com.google.gms.google-services` Gradle plugin. Firebase's own setup guide
covers it. Then add the dependency:

```kotlin
dependencies { implementation("io.hamla:hamla:0.1.1") }
```

In the `Application` class:

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Hamla.init(this, "<businessId>")
    }
}
```

The SDK declares its own `FirebaseMessagingService`. Android delivers push to
only one such service. If the app already has one, keep it and forward to Hamla:

```kotlin
override fun onNewToken(token: String) { Hamla.setPushToken(token); /* yours */ }
override fun onMessageReceived(message: RemoteMessage) {
    if (Hamla.handleMessage(this, message)) return
    // the app's own handling
}
```

Activities with `launchMode` `singleTop` or `singleTask` call
`Hamla.handleIntent(this, intent)` in `onNewIntent`, so a tap that reaches an
open app is counted.

The status-bar icon is the one Firebase already uses for background pushes.
Android draws it from its alpha only, so the full-colour app icon shows as a
blob. Name a white-on-transparent drawable in the manifest's `<application>`:

```xml
<meta-data android:name="com.google.firebase.messaging.default_notification_icon"
    android:resource="@drawable/ic_stat_notify" />
<meta-data android:name="com.google.firebase.messaging.default_notification_color"
    android:resource="@color/brand" />
```

### Flutter

Add `hamla_flutter` to `pubspec.yaml` (`flutter pub add hamla_flutter`), then start it before `runApp`:

```dart
import 'package:hamla_flutter/hamla_flutter.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  Hamla.start('<businessId>');
  runApp(const MyApp());
}
```

The plugin passes the APNs token on and counts taps itself. The native parts
are still needed:

- Android: Firebase (`google-services.json` and the Gradle plugin), as above.
- iOS: the Push Notifications capability and the Notification Service
  Extension, as above. The plugin is a Swift package, so turn on Flutter's
  Swift Package Manager support (`flutter config --enable-swift-package-manager`).

The calls are the same as native, and each one returns a `Future`:
`Hamla.identify`, `Hamla.installId`, `Hamla.screen`, `Hamla.observer`, `Hamla.track`, `Hamla.reset`, `Hamla.setPushEnabled`, `Hamla.requestPushPermission()`
(which returns whether notifications are allowed), and `Hamla.doctor()`.

**Check:** build and run. With `debugLogs = true` (Android) or
`debugLogs: true` (iOS), the console prints Hamla's checklist at start.

## 2. Give Hamla the app's push key

Hamla sends through the app's own Apple and Firebase keys, so pushes come from
the app itself. Save each key once, from your terminal. Hamla checks it with
Apple or Google before saving and stores it encrypted.

**iOS: an APNs auth key (.p8).** Go to Apple Developer → Certificates,
Identifiers & Profiles → Keys → +, tick Apple Push Notifications service, and
choose **Sandbox & Production**. Note the Key ID and your Team ID (shown under
Membership). Apple has no API for this step, so a person does it once; the key
serves every app of the team. Delete the downloaded .p8 after saving it here.

```bash
curl -sS -X PUT https://app.hamla.io/api/push/app-keys \
  -H "Authorization: Bearer $HAMLA_SECRET_KEY" -H "Content-Type: application/json" \
  -d "$(jq -n --rawfile p8 AuthKey_ABC123DEFG.p8 \
        '{platform:"ios", appId:"com.example.app", keyId:"ABC123DEFG", teamId:"TEAM123456", p8:$p8}')"
```

**Android: a Firebase service account that can only send.** Go to Google Cloud
console → IAM & Admin → Service Accounts in the app's Firebase project. Create
an account with **only** the role *Firebase Cloud Messaging API Admin*, then
add a JSON key. Hamla refuses a key that can also read the project's data
(Firestore, Realtime Database, Auth users, Storage), change its access, or
make more keys. Firebase's own default admin account can do all of these, so
it is refused.

With the `gcloud` command line, signed in as someone who owns the Firebase
project (`gcloud auth login`), the whole step runs from the terminal:

```bash
PROJECT=your-firebase-project-id   # project_id in app/google-services.json
gcloud iam service-accounts create hamla-push --project "$PROJECT" --display-name "Hamla push (send only)"
gcloud projects add-iam-policy-binding "$PROJECT" \
  --member "serviceAccount:hamla-push@$PROJECT.iam.gserviceaccount.com" \
  --role roles/firebasecloudmessaging.admin --condition None
gcloud iam service-accounts keys create service-account.json \
  --iam-account "hamla-push@$PROJECT.iam.gserviceaccount.com"
```

```bash
curl -sS -X PUT https://app.hamla.io/api/push/app-keys \
  -H "Authorization: Bearer $HAMLA_SECRET_KEY" -H "Content-Type: application/json" \
  -d "$(jq -n --rawfile sa service-account.json '{platform:"android", appId:"com.example.app", serviceAccount:$sa}')"
rm service-account.json   # Hamla keeps its own sealed copy; never commit the key
```

`appId` is the bundle id on iOS and the application id on Android.

**Check:** the answer is `"success": true`. Otherwise `error` is one of the
codes below and `message` says what to change.

| error | meaning |
|---|---|
| `invalid_app_id` | `appId` is not a bundle or application id |
| `invalid_p8`, `invalid_apple_id` | the .p8 text, Key ID or Team ID is malformed |
| `invalid_service_account` | not a service-account JSON key |
| `key_rejected` | Apple or Google refused the key (revoked, wrong team, wrong project) |
| `key_too_powerful` | the service account can do more than send; `message` lists what |
| `key_check_failed` | Apple or Google could not be reached; nothing was saved, try again |

`GET /api/push/app-keys` lists the saved keys, without their secrets.
`DELETE /api/push/app-keys?platform=ios&appId=…` removes one.

## 3. Say who the person is

After sign-in and sign-up, before anything else about the person:

```swift
Hamla.identify(userId: user.id, email: user.email, name: user.name)   // iOS
```
```kotlin
Hamla.identify(userId = user.id, email = user.email, name = user.name) // Android
```

Pass the app's own user id whenever you have it. On sign-out, call
`Hamla.reset()`. The phone stops getting that person's pushes and starts over
as no one.

### Then prove it from your server

`Hamla.identify` runs inside the app, where anyone can type any email. So a
push meant for one person (an order update, a reminder) goes to a phone only
once the business's own server says the phone is theirs, or the phone's own
sign-up made the person. Pushes to everyone who allowed them do not wait for
this.

After sign-in, send the install id to your server with the request your app
already makes:

```swift
let installId = Hamla.installId          // iOS
```
```kotlin
val installId = Hamla.installId()        // Android
```
```dart
final installId = await Hamla.installId(); // Flutter
```

Your server, which already knows who is signed in, tells Hamla with the
business's **secret** key (`sk_live_…`). Never put this key in
the app.

```bash
curl https://app.hamla.io/api/sdk/identify \
  -H "Authorization: Bearer $HAMLA_SECRET_KEY" \
  -H "Content-Type: application/json" \
  -d '{"visitorId":"<installId>","identity":{"platformCustomerId":"<your user id>","email":"<their email>"}}'
```

`platformCustomerId` is required: it is what makes the link verified. Call it
on every sign-in; a second call for the same phone and person changes nothing.
After `Hamla.reset()` the install id is new, so the next sign-in sends the new
one.

## 4. Ask for permission at the right moment

`Hamla.requestPushPermission()` (iOS) or `Hamla.requestPushPermission(activity)`
(Android 13+). Ask after the person does something that makes the reason
clear, such as booking, saving or ordering, not on first launch. A phone is
registered with Hamla only once the person allows notifications. If they turn
notifications off later, Hamla is told the next time the app opens.

### Let people turn Hamla's pushes off

People stop Hamla's pushes in any of these ways, and each one stops sending to
that phone:

- Notifications off for the whole app, in the phone's settings. Hamla hears it
  the next time the app opens.
- Android: a long-press on one of Hamla's pushes, then turning that kind of
  notification off (Hamla's channel). The app's other notifications keep working.
- The app's own switch, such as "Offers and news" in its settings:

```swift
Hamla.setPushEnabled(false)   // iOS: and true to turn it back on; read it with Hamla.pushEnabled
```
```kotlin
Hamla.setPushEnabled(false)   // Android
```
```dart
await Hamla.setPushEnabled(false); // Flutter; await Hamla.pushEnabled() reads it
```

The switch is kept across launches and touches only Hamla's pushes. Signing
out is not one of these: `Hamla.reset` (step 3) keeps the phone's pushes for
everyone and stops only the signed-out person's own.

## 5. Report the moments that matter

Each moment is sent from one place only: the app or the server, never both.
Sending it from both counts it twice, and Hamla then sees two bookings where
there was one.

Ask one question of each moment: **where is it true?**

- **On the server** when your server decides it or records it: a payment, an
  order, a booking saved to your database, a subscription that starts or ends,
  an account created. Send it from the server with `POST /api/sdk/track` and the
  secret key (see https://hamla.io/AGENTS.md). The server's word cannot be faked from
  a phone, it counts people on the web and in the app the same way, and it still
  arrives when the app is closed or offline.
- **In the app** when only the phone knows it: the person viewed a product,
  started a checkout they did not finish, tapped "share", turned on dark mode.
  Nothing reaches your server, so `Hamla.track` is the only way Hamla hears it:

```swift
Hamla.track("viewed_product", properties: ["product": "Haircut"])
```
```kotlin
Hamla.track("viewed_product", mapOf("product" to "Haircut"))
```

| The moment | Send it from |
|---|---|
| Paid, ordered, refunded, subscribed, cancelled | Server |
| Signed up, booked, form sent, anything your server saves | Server |
| Viewed, added to cart, started checkout, shared, searched | App |
| Screens | App, with `Hamla.screen` (step 6) |

When an existing app already sends some of these from its server (to Hamla,
or to its own analytics that you are moving to Hamla), keep them there and add
only what the phone alone knows. Before adding a `Hamla.track` call, search
the server code for the same event name.

A moment that can be reported more than once from the server (a webhook that
retries) sends the same `idempotencyKey` each time, such as the order id, and
Hamla records it once.

App events, `identify` and `reset` are kept on the phone until Hamla has them: they
survive a bad network, a Hamla outage and the app closing, and an event stays with
the person who was signed in when it happened.

## 6. Decide where a tapped link goes

A tap on a push always opens the app, and is counted. The push's link (or the
tapped button's) then opens a screen of the app that declares it: an Android
intent filter, an iOS URL scheme or universal link. A web link no screen
declares shows in an in-app browser over the app (a Custom Tab on Android,
Safari's sheet on iOS), and the person returns to the app with Back or Done.
The SDK never sends the person out to the browser app.

### Tell Hamla the app's screens

The SDK reports every screen the person opens with no code: each Activity on
Android and each view controller on iOS, by its class name (containers such as
navigation and tab controllers are skipped). Turn it off with
`Hamla.autoScreens = false` before `Hamla.start`.

A name alone tells Hamla what people look at, not how to open it again. For
the screens a push should land on, add one line with the deep link that opens
that same screen.

Apps that draw every screen in one Activity or view controller (Flutter,
Jetpack Compose, SwiftUI, React Native) get no screens on their own: the SDK
sees one screen, the app itself. Report every screen the person can see, not
only the ones a push should open: each tab, each list, each detail page and
each full-screen sheet. A screen nobody reports is a screen Hamla never knows
exists.

```swift
Hamla.screen("Product", link: "yourapp://item/42")   // iOS
```
```kotlin
Hamla.screen("Product", "yourapp://item/42")         // Android
```
```dart
MaterialApp(navigatorObservers: [Hamla.observer])    // Flutter: every named route, no code
await Hamla.screen('Product', link: 'yourapp://item/42'); // or by hand
```

A screen is a `page_view`, the same event a web page sends, so Hamla reads the
app's screens next to the site's pages and picks the link for each push.
Report only links your app really opens (see above): a push carries them
back to the app unchanged.

Three rules make the links work:

- **One path per kind of screen**, with the id in the path:
  `yourapp://orders`, `yourapp://order/42`, `yourapp://profile`. Not one
  catch-all such as `yourapp://open?screen=order&id=42`: Hamla groups pages by
  their path, so every screen of a catch-all reads as the same page.
- **Report a screen when it shows, and again when the person comes back to
  it** (a page above it or a sheet over it closed). In Flutter,
  `Hamla.observer` does both for named routes; for screens you report by hand,
  a `RouteObserver` with `RouteAware.didPush` / `didPopNext` does it.
- **Report once the id is known.** A screen that loads its id from the server
  (a chat that opens before it knows which one) reports when the id arrives,
  not before.

To route links yourself (your router, an in-app browser), set a handler.
Flutter: set it before `Hamla.start`, so the tap that launched the app reaches it.

```swift
Hamla.linkHandler = { url in router.open(url) }
```
```kotlin
Hamla.setLinkHandler { url -> router.open(url) }
```
```dart
await Hamla.setLinkHandler((url) => router.go(url));
```

## 7. Verify

Run `Hamla.doctor()` and print it. On iOS, call it off the main thread, or use
`Hamla.doctor { report in print(report) }`. It must start with
`Hamla: ready for push.` Every line that fails carries a `fix:`. Do that fix
and run it again.

Then use the app for a minute: open each tab, a detail page, a sheet, and go
back. Ask Hamla in chat "what did my phone just report?". Every screen you
opened appears with its own link, and every moment from step 5 appears once.
A screen that is missing, or an event that appears twice, is fixed before
release.

Then ask the owner to send a test push from Hamla to their own phone, or ask
Hamla in chat to do it. A tap on it opens the app (and its link, as in step 6)
and shows as a click on the campaign.

## 8. Let Hamla show messages inside the app

From SDK 0.2.0, Hamla's campaigns can show a message inside the app: on top
of a screen (a sheet, a banner or a card), or in a place you add once. The
owner makes and approves each message by chat; Hamla checks it before it
shows, and it runs in a sealed web view that can only ask the app to close
it, count a tap, open one of the app's screens (step 6) or ask for push.
Nothing to add for messages on top: the screens from step 6 are enough.

**Wear the app's look.** Call once the theme is known, and again when it
changes (dark mode):

```swift
Hamla.setMessageTheme(accent: "#e8590c", onAccent: "#ffffff", surface: "#ffffff", text: "#1f1a17", muted: "#7a706a", font: "-apple-system", radius: "16px")
```
```kotlin
Hamla.setMessageTheme(accent = "#e8590c", onAccent = "#ffffff", surface = "#ffffff", text = "#1f1a17", muted = "#7a706a", radius = "16px")
```
```dart
final s = Theme.of(context).colorScheme;
Hamla.setMessageTheme(accent: s.primary, onAccent: s.onPrimary, surface: s.surface, text: s.onSurface, muted: s.onSurfaceVariant, radius: 16);
```

**Add one slot where a band fits** (under a screen's header, above a list).
Empty, it takes no space. Name it in lower-case words, and keep the name:
Hamla's campaigns fill it by that name.

```swift
stack.addArrangedSubview(HamlaSlotView(name: "home_top"))   // iOS (Auto Layout sizes it)
```
```kotlin
layout.addView(HamlaSlotView(context, "home_top"))           // Android
```
```dart
Column(children: [header, const HamlaSlot('home_top'), list]) // Flutter
```

A message can wait for a moment the app tracks (`Hamla.track("saved_item")`),
so report the moments from step 5 the owner may want to answer.

**Show a new message without a reopen.** When the owner approves, pauses or
replaces a message, Hamla sends a silent "check now" ping with the push key
from step 2; it carries nothing and shows nothing. Phones also check on every
screen change and every return to the app, so without a key nothing breaks.

- Android: nothing to add. The SDK joins the ping's Firebase topic at start,
  also when the person has not allowed notifications. An app with its own
  `FirebaseMessagingService` already forwards to `Hamla.handleMessage`.
- iOS: turn on Background Modes → Remote notifications, and forward the push
  (Flutter does this for you):

```swift
func application(_ application: UIApplication, didReceiveRemoteNotification userInfo: [AnyHashable: Any],
                 fetchCompletionHandler done: @escaping (UIBackgroundFetchResult) -> Void) {
    if Hamla.handleRemoteNotification(userInfo) { done(.noData); return }
    done(.noData) // or your own handling
}
```

iOS only delivers it to phones that allowed push, and may hold it back; such
a phone shows the message on its next screen.

**Check:** run the app, open the screen with the slot, and ask Hamla in chat
"what can my app show?". The slot and the SDK version appear.

## What the SDK never does

- It never sends push itself, and it holds no key. Hamla sends, through the
  key saved in step 2, only to people a campaign the owner approved targets.
- It never registers a phone whose person has not allowed notifications.
- It never throws into the app. Every network call runs in the background
  with a 10-second timeout.
