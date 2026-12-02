# Third-party notices

Section 6 of [LICENSE](LICENSE) requires that this file ship with every copy of Dose, modified or not.
It lists everything that is not the author's own work, in the two forms that matter: what is **inside the
APK** somebody installs, and what was only ever **used to build** it.

Dose links no networking library, no analytics SDK, no advertising identifier and no Google Play Services
API — there is no `INTERNET` permission in the manifest, so there is nothing to list on that front.

## Inside the APK

### Android Jetpack (AndroidX) and Jetpack Compose — Apache License 2.0

Copyright The Android Open Source Project / Google LLC. Distributed under the Apache License, Version 2.0
(<http://www.apache.org/licenses/LICENSE-2.0>). Used for: `androidx.core:core-ktx`,
`androidx.activity:activity-compose`, `androidx.lifecycle:lifecycle-runtime-ktx`,
`androidx.lifecycle:lifecycle-process`, `androidx.biometric:biometric` (1.4.0-rc01 — a release candidate,
deliberately: it is the first version whose device-credential path behaves as the lock gate needs),
`androidx.fragment:fragment`, `androidx.sqlite:sqlite`, and the Compose BOM with `compose.ui`,
`compose.ui.graphics`, `compose.material3` and `compose.material.icons.core`. Versions are the ones pinned
in `app/build.gradle.kts` and `gradle/libs.versions.toml`; the BOM is `2026.11.01`.

### Kotlin standard library — Apache License 2.0

Copyright JetBrains s.r.o. <https://kotlinlang.org>. `kotlin-stdlib` and its dependencies are packaged into
the APK; the Compose compiler plugin ships nothing at runtime.

### SQLCipher Community Edition — BSD-style license

Copyright (c) 2025, ZETETIC LLC. Used as `net.zetetic:sqlcipher-android:4.20.0` to open the app's databases
(`androidx.sqlite` supplies the `SupportSQLiteDatabase` interfaces it returns). The Community Edition is
distributed under the BSD-style license reproduced below, **which requires attribution and reproduction of
the license grant** in the application and/or the materials distributed with it. This file is that
reproduction, and it is published with the source. **Stated gap rather than glossed over:** the app itself
has no licences screen yet, so an APK installed on its own does not carry these words on-device — this
file, shipped with the source, is where they live today. Putting them in the app is open work, recorded as
such in [README.md](README.md).

    Copyright (c) 2025, ZETETIC LLC
    All rights reserved.

    Redistribution and use in source and binary forms, with or without
    modification, are permitted provided that the following conditions are met:
        * Redistributions of source code must retain the above copyright
          notice, this list of conditions and the following disclaimer.
        * Redistributions in binary form must reproduce the above copyright
          notice, this list of conditions and the following disclaimer in the
          documentation and/or other materials provided with the distribution.
        * Neither the name of the ZETETIC LLC nor the
          names of its contributors may be used to endorse or promote products
          derived from this software without specific prior written permission.

    THIS SOFTWARE IS PROVIDED BY ZETETIC LLC ''AS IS'' AND ANY
    EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
    WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
    DISCLAIMED. IN NO EVENT SHALL ZETETIC LLC BE LIABLE FOR ANY
    DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
    (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
    LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
    ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
    (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
    SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

Zetetic's own notice (<https://www.zetetic.net/sqlcipher/license/>) requires the licenses of SQLCipher's
dependencies be carried too, so they are here:

- **SQLite** — Public Domain. <https://www.sqlite.org/copyright.html>. "The author disclaims copyright to
  this source code."
- **OpenSSL** — distributed under the Apache License v2.0, or dual OpenSSL and SSLeay licenses
  (<https://openssl-library.org/source/license/index.html>). Copyright (c) The OpenSSL Project.
  All rights reserved. "This product includes software developed by the OpenSSL Project for use in the
  OpenSSL Toolkit (<https://www.openssl.org/>)".

### Knock sounds — original to this project

`app/src/main/res/raw/` holds the knock and firm-ask sounds. They were synthesized by
`tools/knock-synth.py` in this repository from generated waveforms — no sample library, no recording of
anything outside this machine — and they fall under [LICENSE](LICENSE). `tools/knock-v1-inaudible.wav` is
the first attempt, kept because it measured too quiet to ship; the measurement itself is in the project
history.

## Used to build, not shipped

| tool | license |
| --- | --- |
| Android Gradle Plugin 9.5.2 | Apache License 2.0 |
| Gradle 9.9.2 | Apache License 2.0; its own bundled dependencies carry their own notices, shipped in the Gradle distribution |
| Kotlin compiler 2.4.21 and Compose compiler | Apache License 2.0 |
| JDK 21 (OpenJDK, build box only) | GPL v2 with Classpath Exception |
| Android SDK / build-tools / platform `android-37` | Android SDK license terms, Google |
| JUnit 4.13.2 (+ `hamcrest-core`) | EPL-1.0 (+ BSD-3-Clause) — `testImplementation`, runs on the build box, never enters the APK |

## Not used

No Firebase, no Play Services, no OkHttp/Retrofit, no WorkManager — asks are scheduled with `AlarmManager`
`setAlarmClock` directly (`Engine.kt`, deliberately: it is the only alarm form Android will not defer for
Doze, and it is what puts the alarm chip in the status bar) — no Room, no Glide/Coil, no third-party icon
font, no ad or crash-reporting SDK of any kind.

---

Missing anything? The version pins above are the machine-readable truth; if this file and
`app/build.gradle.kts` disagree, the build script wins and this file is a bug — open it as one.
