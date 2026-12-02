# Dose — Android medication reminders that do not stop

**Alpha software. Use it at your own risk and on your own responsibility.** There is no warranty, and
section 9 and 10 of [LICENSE](LICENSE) say so in more words: if it misbehaves it can miss a dose, waste
your time, or make your phone noisy at a bad hour. Nothing here has been tested on anyone but the
author's own handset. **Keep your own backup.** The app has no cloud and no account. It can write you a CSV of your own log, to
a place you choose through Android's file picker, and that file is the whole of its escape hatch — there
is no restore, and system backup is switched off (`allowBackup="false"`).

Read the **"What has not been proven"** list below before you decide this is worth your time. It is the
honest state of the thing, written by the person who did not build it.

## What it does

It reminds you to take medication and does not accept silence. A reminder you ignore becomes a loud,
repeating full-screen ask that continues until you press Yes or No, with a rising volume ladder and an
opt-in switch to let it through Do Not Disturb. Times, doses and answers are stored in an encrypted
database on the phone (SQLCipher), opened behind a biometric or device-credential gate.

## What it is not allowed to do

There is no `INTERNET` permission in `app/src/main/AndroidManifest.xml`. Not "restricted" — absent. No
analytics, no crash reporter, no networking library, no account, no phone-home of any kind. Check it on a
built APK, against the build-tools on your own machine, rather than trusting this sentence:

```
aapt2 dump badging app-release.apk | grep -c INTERNET        # prints 0
aapt2 dump badging app-release.apk | grep uses-permission    # the eleven it does ask for
```

Do not verify it by grepping the manifest: the word `INTERNET` appears in a comment there, so a grep of
that file counts prose. The dependency list is equally short — androidx, Compose, SQLCipher, Kotlin, and
nothing else that can talk to anyone.

The database file is encrypted at rest. It is still readable by anyone who roots the phone or who has
your unlocked phone in hand, which is the normal limit of a phone-based app and not something this one
pretends to beat.

## What has not been proven

This is not a finished product with a to-do list. Several central behaviours have never been confirmed
by a human being seeing or hearing them on a real phone:

- **An ask heard from another room.** The loud ladder has never been listened to end to end, rung by
  rung. A reminder nobody hears is the worst failure this app can have, and it is still the most serious
  open thing about it.
- **The time shown on an ask card** has never been read off a screen by the person who was expecting it.
- **Moving a reminder to a minute that has already passed** has never been practised on a phone.
- **The database schema upgrade path** has never been exercised against a genuinely old file.
- **Downgrading** (installing an older build) has never been tested, and on a real phone it means an
  uninstall, which destroys the data first.
- **Photographing a pill** in the app and finding the picture in the entry the next day: untested.
- **Start-up is slow.** About 1.7 seconds of work before the first frame when an ask opens the app.
  Measured, disclosed, unfixed.
- **The app has no licences screen**, so an installed APK does not carry its own attribution text on
  device. [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) is where those words live today.
- Several leftover test entries are still sitting in the author's own phone, still asking him at their
  scheduled times. He has not cleaned them up. That is the state of this thing.

## Building it

You need a JDK 21 and an Android SDK (platform 37.2, build-tools; `minSdk` 26, `targetSdk` 36, arm64-v8a
for the shipped shape). There is no Gradle wrapper in this repository on purpose — nothing is fetched
from a URL that this repo does not name — so use your own Gradle 9.x:

```
printf 'sdk.dir=/path/to/Android/sdk\n' > local.properties     # machine-specific, not committed
gradle --console=plain :app:assembleRelease
```

`tools/dose-build.sh` is the script the author actually uses; it pins the Gradle version, a private SDK
location and a private cache, and is worth reading before you trust your own command line. Tests are JVM
unit tests, no emulator:

```
gradle --console=plain :app:testDebugUnitTest
```

There is deliberately **no `:app:testReleaseUnitTest`**. The tests are pure JVM — they never touch a device,
a sensor, or the framework — so running them once, against the debug variant, is the whole run; asking Gradle
for a release test task is an error, not a slower path. The suite is eleven classes and sixty cases.

One class behaves differently in this copy than in the author's, and says so out loud rather than passing
quietly. `VersionLedgerTest` reads a `## Versions` ledger and one `RELEASE-<version>.md` note per version.
That is the author's working record, and this snapshot holds it back on purpose — so all seven cases in that
class report as **skipped** here, each carrying the reason, instead of failing a stranger's clean checkout.
It decides "this is a published snapshot" from a sentence that appears in this page and nowhere in the
author's README, deliberately *not* from the absence of a ledger: a working copy that simply lost its ledger
still fails, loudly.

Measured on 2026-12-01 by building and running the suite twice — once in the author's tree, once in a copy of
exactly these 68 files — so this is what you should expect, not what is hoped for:

| tree | cases | skipped | failures |
| --- | --- | --- | --- |
| the author's working copy | 60 | 0 | 0 |
| this published copy | 60 | 7 (every case of `VersionLedgerTest`) | 0 |

Anything else means this copy is not what it says it is. Before this was sorted out, the published copy was
run against the ledger rules and **four of its six cases failed** — `README.md has no '## Versions' section` —
which was the script's fault and not the reader's; the full suite reporting only skips is the fix.

**No binary is published.** The newest build is versionCode 10, `0.1.9-alpha`; the version is not baked into
the source as a constant, so the number on this page and the number `build.gradle.kts` will build are checked
against each other by a test (`VersionLedgerTest`), not by anyone's memory — and, as **Building it** says,
that is one of the checks that skips in this copy, because the ledger it compares against is the author's and
is not published. The number on this page is therefore a claim to test, not a fact to trust: build the source
and read `versionName` back off the APK (`aapt2 dump badging`) before repeating it to anyone. If you build it
you will
get a different file hash from anyone else's build, including a second build on the same machine — that
was measured, five builds of one commit produced five different hashes for the same 13 MB output. So
never treat a hash as proof that a build came from this source. What *is* checkable is declared identity:
package name, `versionCode`, `versionName`, the permission list, and the signing certificate. If a
`versionCode` you are handed is lower than the newest one in the source, someone rebuilt an older tree —
that is what the ledger at the bottom of `build.gradle.kts`'s neighbours in the docs is for.

## Signing — a real limitation

Builds so far are signed with the **Android debug key**, not a release key. Consequences: the APK can be
reinstalled over itself only by the same key on the same machine; anyone else's build of the same source
needs an uninstall first, which erases the data; and nobody can verify who built an APK. Anyone
installing a build from a stranger should expect it to have a different certificate from anyone else's.

## License

Dose is licensed under the **Functional Use License v1.0 (FUAL-1.0)** — full text in
[LICENSE](LICENSE), the same licence as the author's other project, Transmute. In short: you may use,
modify and even sell it, free of charge and without asking; you must keep the copyright, licence and
attribution notices, and carry [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) with redistributed copies
(section 6); your modifications may stay private (section 5); and there is no warranty at all (sections 9
and 10). Attribution form, section 4:

```
Original project: https://github.com/Dimensionalexpressions/Dose
```

Third-party components — Jetpack Compose, androidx, SQLCipher, Kotlin — remain under their own licences,
listed with their texts in THIRD-PARTY-NOTICES.md.

## About this repository

This is a snapshot of one commit from a project developed against one person's phone and one build
machine. It is published as source, in one commit, because that is the smallest honest thing to give out.
The author's own working notes, test captures and screenshots of his device are not here — the app stores
nothing about anyone else, so there is nothing else to publish and nothing to hide beyond his own data.
