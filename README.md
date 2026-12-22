# Wimple: Whooing sIMPLE client for Android

A third-party Android client for [whooing.com](https://whooing.com), a Korean
double-entry personal accounting service. Wimple focuses on quick manual entry
and on turning bank and card push notifications into ledger entries.

- **Google Play**: <https://play.google.com/store/apps/details?id=com.blogspot.charlie0301>
- **User guide (Korean)**: [USAGE.md](USAGE.md)
- **Changelog**: [English](CHANGELOG.md), [한국어](CHANGELOG.ko.md)
- **Developer docs (Korean)**: [docs/Home.md](docs/Home.md)
- **Feedback and inquiries**: [Whooing developer forum](https://whooing.com/#forum/developer/ko/app_list/0/_/28698)

## Features

- **Quick entry**: built-in calculator, suggestions from recent and frequent
  items (including Korean initial-consonant search), and drafts that survive
  leaving the page.
- **Entry list**: entries grouped by day, with editing, deletion, and the
  upcoming monthly items on top.
- **Reports**: balance sheet (자산부채) and income and expenses (비용수익) with
  charts, optional group totals, and budgets.
- **Automatic classification of bank notifications (beta)**: suggests the title,
  amount, and both accounts for you to confirm. It uses on-device AI (Gemini
  Nano) where available, and rules plus your confirmed entries elsewhere.
- **Forwarding to Whooing**: sends notifications from selected apps to Whooing's
  own parser (외부입력).
- **Home-screen widget**: a month calendar with daily income, expense, and net.
- **News sharing**: posts a shared article to Whooing's money news board.
- **App lock**: fingerprint, face, or the phone's own screen lock.
- **Display**: dark mode, two-pane layout on tablets and unfolded foldables,
  Korean and English UI.

Requires Android 8.0 (API 26) or later and a Whooing account.

## Building from source

You need:

- a recent Android Studio that supports Android Gradle Plugin 9.1
- JDK 17 or later to run Gradle (the one bundled with Android Studio works)
- Android SDK Platform 36
- a Whooing app secret, which you get by registering your own app at whooing.com

Steps:

1. Clone the repository.
2. Copy `wimple/local.properties.example` to `wimple/local.properties` and set
   `WIMPLE_APP_SECRET`. An environment variable of the same name also works. The
   file is gitignored; never commit the secret.
3. Set `appID` in
   [WimpleImpl.java](wimple/app/src/main/java/kr/blogspot/charlie0301/wimple/impl/WimpleImpl.java)
   to the ID of your app. The secret only works with the app it was issued for.
4. Open the `wimple/` directory in Android Studio, or build from the command
   line:

   ```
   cd wimple
   ./gradlew :app:assembleDebug
   ```

The app compiles without the secret, but logging in to Whooing will fail.

Run the unit tests, which need neither a device nor a Whooing account:

```
./gradlew :app:testDebugUnitTest
```

## Permissions and data

- **Internet**: used to talk to whooing.com. When you share an article, Wimple
  also fetches the linked page to suggest its title.
- **Notification access** (optional): requested when you turn on one of the bank
  notification features. Wimple handles notifications only from the apps you
  select.

Wimple has no server of its own. Entries go to Whooing, and notifications are
classified on the device. A classification log can be emailed to the developer,
but only if you agree and send the message yourself. See
[USAGE.md, section 12](USAGE.md#12-개인정보와-데이터) for details (Korean).

## Tech stack

Kotlin and Java, AndroidX, Material Components, ViewBinding, OkHttp 4,
MPAndroidChart, ML Kit GenAI Prompt API, and Kotlin coroutines. Tests use JUnit,
Robolectric, and MockWebServer.

## License

MIT, see [license.txt](license.txt). One icon is used under the
[graphicloads](http://graphicloads.com/license/) license.
