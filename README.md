# SMS Recovery

Android app that recovers deleted SMS by scanning the phone's raw SMS database files.
It is for messages that are gone from the inbox, the archive and the recycle bin.

**Needs a rooted phone** (Magisk, KernelSU or similar). Android gives no app access to deleted
SMS any other way.

## What it can recover

Deep scan copies the telephony provider's `mmssms.db` files (and their `-wal` / `-journal`
companions) with root and looks in two places:

| Source | What it holds | Notes |
| --- | --- | --- |
| Receive log (`raw` table) | Received SMS, including multi-part ones | Android keeps a copy of each incoming SMS for a while after delivery, even when the message is deleted from the inbox. Android clears old entries itself. |
| Free space | Any SMS row, received or sent | Rows left in unused parts of the database, its write-ahead log or its journal. Stock Android wipes deleted rows (`secure_delete`), so this only finds messages on phones whose vendor build does not. |

Messages that are still in the inbox are left out of the results.

In practice: recently received messages have a good chance; sent messages, and anything deleted
long ago, usually cannot be recovered on stock Android. Scan as soon as possible after the
deletion.

Results can be searched, copied and exported to CSV. The app requests no permissions and has no
internet access; nothing leaves the phone.

### Without root

"Scan files…" runs the same scan on database files you pick, for example `mmssms.db` files pulled
from a custom-recovery backup. Newer Android versions keep two of them: the receive log under
`/data/user_de/0/com.android.providers.telephony/databases` and the current messages under
`/data/data/com.android.providers.telephony/databases`. Select both together; without the second
one the app cannot tell which messages are still in the inbox and says so in the result.

## Build

Needs JDK 17 and the Android SDK.

```
./gradlew assembleRelease        # app/build/outputs/apk/release/
./gradlew testDebugUnitTest lintRelease
```

Release signing reads `keystore.properties` in the project root (`storeFile`, `storePassword`,
`keyAlias`, `keyPassword`); without it the release APK is unsigned.

## Dependencies

The app ships with one library, the Kotlin standard library. Every artifact Gradle downloads is
pinned by SHA-256 in `gradle/verification-metadata.xml`, and

```
python3 scripts/check-dependencies.py
```

checks all of them (app, tests and build tools) against the [OSV](https://osv.dev) vulnerability
database. After changing a version, regenerate the pins first:

```
./gradlew --write-verification-metadata sha256 testDebugUnitTest assembleRelease lintRelease
```
