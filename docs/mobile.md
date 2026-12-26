# Android and iOS apps

The engine opens sockets and files. On a phone the app that contains it needs permissions, a place for the files and a plan for the background. This page says what the library does for you, and what only the app can do.

## Android

[samples/android-sample](https://github.com/yuroyami/KiteTorrent/tree/main/samples/android-sample) is a small app that downloads into its own storage or into a folder that the user has picked, and goes on after a restart. It stops when Android ends its process, because it has no service. Build it with `./kotlin build -m android-sample`.

!!! warning "Android 5 and 6"
    Some of what your app needs for these is not on the device, and your build has to add it:

    - ktor's `ktor-client-cio` uses classes of Java 8 that came with Android 7. Without them **the whole app crashes** at the first `https://` tracker or web seed, and nothing can catch that. If the `minSdk` of your app is below 24, switch on [core library desugaring](https://developer.android.com/studio/write/java8-support#library-desugaring):

        ```kotlin
        android {
            compileOptions { isCoreLibraryDesugaringEnabled = true }
        }
        dependencies {
            coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
        }
        ```

      Even then https can stop there for as long as the engine runs, because the selector of ktor ends when a connection is closed at the wrong moment. The library has one of its own for all other traffic, but `ktor-client-cio` does not take it. If https matters to you on these versions, use another ktor engine, such as `ktor-client-okhttp`. This project does not test with that one.

    - The Kotlin Toolchain 0.15.0 translates each library of an app without looking at the others. The app then fails with a `NoSuchMethodError` for a method such as `Job.cancel$default`. Set `minSdk: 24` there, as the sample does. The Android Gradle plugin does not have this problem.

### Permissions

The library declares none, because the build tool that packs it cannot put one into the artifact. Your app needs this in its `AndroidManifest.xml`, or every connection fails:

```xml
<uses-permission android:name="android.permission.INTERNET" />
```

Android grants it without asking the user. Two others depend on what you do:

| Permission | When you need it |
|---|---|
| `android.permission.ACCESS_LOCAL_NETWORK` | Your app targets SDK 37 or later, and shall reach the router for port mapping, or peers in the same network. The user is asked for it. Without it these connections fail and the rest works. An app that targets SDK 36 or less has it with `INTERNET`, and must not declare it. |
| `android.permission.CHANGE_WIFI_MULTICAST_STATE` | Peers in the same Wi-Fi shall find each other without a tracker. Hold a [`MulticastLock`](https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock) while you download, because Android hides multicast from apps without one. |
| `android.permission.FOREGROUND_SERVICE` and the one for the type of your service | Downloads shall go on while the app is not visible. |

The setting `usesCleartextTraffic` makes no difference. The engine speaks to `http://` trackers and web seeds over its own sockets, and Android applies this setting only to its own HTTP clients. `https://` goes through your ktor client.

### Where the files go

`FileDiskIo` takes a path. An app cannot write to a path like `/downloads`. These work without any permission:

| Place | Path | Who sees the files |
|---|---|---|
| Storage of the app | `context.filesDir` | Only your app. They are deleted with it. |
| Cache of the app | `context.cacheDir` | Only your app. Android deletes them when it needs space, so it is only for what can be downloaded again. |
| Storage of the app on the shared volume | `context.getExternalFilesDir(null)` | The user, over USB. They are deleted with the app. |

```kotlin
val disk = FileDiskIo(torrent.storage, File(context.filesDir, "downloads").path)
```

To put the files where the user wants them, let the user pick a folder with `ACTION_OPEN_DOCUMENT_TREE`. What you get is a `content://` address and not a path, and only your app may open the documents in it. `DocumentDiskIo`, which is in the Android artifact only, asks your app for each file:

```kotlin
val disk = DocumentDiskIo(torrent.storage) { file, forWriting ->
    val document: Uri? = findDocument(torrent.files[file].path, create = forWriting)
    document?.let { contentResolver.openFileDescriptor(it, "rw") }
}
```

If a document is not there any more, the function has to return null and not throw, or the file is not fetched again. Do not keep the address of a document without a way to look again: once it is deleted, opening it throws a `FileNotFoundException`, an `IllegalArgumentException` or a `SecurityException`, depending on who has the documents. `Folder.kt` in the sample has the part that finds and makes the documents. Three things are different from `FileDiskIo`:

- `moveStorage` and `renameFile` fail, because there are no paths.
- There is no part file. If you do not want a file, and it shares a piece with one that you want, it is made anyway and gets the bytes of that piece.
- The documents have to allow writing at any place. Those on the device do. Those of a cloud provider often do not, and then the torrent stops with an error.

Do not ask for `MANAGE_EXTERNAL_STORAGE`. Google Play allows it only for file managers and the like.

### In the background

Android may end the process of an app that is not visible, without telling it. Save the resume data when the app goes out of sight, and keep the engine in the `Application` or a service, not in an activity.

To go on downloading, run a foreground service. For apps that target Android 15 or later, one of the type `dataSync` runs for 6 hours a day at most. On Android 14 and later a [user-initiated data transfer job](https://developer.android.com/develop/background-work/background-tasks/uidt) is an alternative. While the device sleeps, Android can hold back the network of everything else.

### When the network changes

Call `engine.networkChanged()` when the device has another network, such as mobile data after Wi-Fi, or has slept. The engine does not notice that by itself, and its old connections would only end when they time out. A `ConnectivityManager.NetworkCallback` tells your app on Android, and `NWPathMonitor` on iOS.

## iOS

[samples/ios-sample](https://github.com/yuroyami/KiteTorrent/tree/main/samples/ios-sample) is a small app that takes a magnet link, downloads into `Documents`, saves when it leaves the screen, and goes on when it comes back. Its engine is in one Kotlin class, `Downloads.kt`, and its screen in one Swift file. With Xcode on a Mac, `./kotlin build -m ios-sample` and then `python3 .github/scripts/ios_sample.py` build it for the simulator and try it there. It has not run on a device. See [how each target is tested](platforms.md#how-each-target-is-tested).

### Settings of the app

| Setting | When you need it |
|---|---|
| `NSLocalNetworkUsageDescription` in `Info.plist` | The engine shall reach the router for port mapping, or peers in the same network. iOS shows this text when it asks the user. |
| `com.apple.developer.networking.multicast` entitlement | UPnP finds the router with multicast. Apple grants this on request. Without it, set `enable_upnp` to `false` in the settings. |
| `UIFileSharingEnabled` and `LSSupportsOpeningDocumentsInPlace` in `Info.plist` | The user shall see the files of your app in the Files app. |

Port mapping without the entitlement needs NAT-PMP, and the engine cannot find the router for that by itself. Pass its address as `gateway`, or set `natpmp_gateway`. See [Engine settings](engine-settings.md).

The library reads the size and the time of files to see whether they have changed. Apple wants a reason for that in the [privacy manifest](https://developer.apple.com/documentation/bundleresources/privacy-manifest-files) of your app, `PrivacyInfo.xcprivacy`, and App Store Connect can refuse an app without it. The sample has such a file. Name the category `NSPrivacyAccessedAPICategoryFileTimestamp` with these reasons:

| Reason | When |
|---|---|
| `C617.1` | Always. It is for files in the container of the app. |
| `3B52.1` | Also, if the user picks a folder with the document picker. |

App Transport Security does not stop `http://` trackers and web seeds, because the engine speaks to them over its own sockets. `https://` goes through `ktor-client-darwin`, which obeys it, so you need no `NSAllowsArbitraryLoads`.

### Where the files go

An app can write only to its own container. Ask the system for the path each time, and do not save it: it changes with updates of the app. Resume data does not depend on it.

```kotlin
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask

val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String
val disk = FileDiskIo(torrent.storage, "$documents/downloads")
```

| Place | What it is for |
|---|---|
| `Documents` | What the user has downloaded and may want to see. |
| `Library/Application Support` | What only the app uses, such as resume data. |
| `Library/Caches` | What can be downloaded again. iOS deletes it when it needs space. |

iCloud backs up the first two. Set `NSURLIsExcludedFromBackupKey` on a folder with large downloads.

A new file can be read after the user has unlocked the device once. If your app sets the stricter protection `NSFileProtectionComplete`, reading and writing fails while the device is locked, and the torrent stops with an error. Do not use it for downloads that shall go on.

### In the background

iOS stops an app shortly after it leaves the screen, and closes its sockets some time later. There is no background mode for a BitTorrent client, and the background downloads of `URLSession` cannot be used for it. Call `beginBackgroundTask`, save the resume data and close the engine when the app goes to the background. Make a new engine when it comes back.

### One framework

Put both libraries into one framework of your own shared module, and write a small class there that Swift calls. That is what `samples/ios-sample` does. Two frameworks that both contain `TorrentInfo` have two different classes with this name, and Swift cannot pass one to the other. For the same reason the project publishes no frameworks. See [Swift](platforms.md#from-java-javascript-and-swift).
