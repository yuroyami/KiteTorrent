# Versions and compatibility

What you can count on when you move to another version, and what is still open. The [changelog](https://github.com/yuroyami/KiteTorrent/blob/main/CHANGELOG.md) says what each version changed.

Nothing has been released yet. The version is a snapshot, and a snapshot may change in any way. The rules below hold from the first release on.

## What is part of the API

The public declarations, as the files in [`kitetorrent/api`](https://github.com/yuroyami/KiteTorrent/tree/main/kitetorrent/api) and [`kitetorrent-session/api`](https://github.com/yuroyami/KiteTorrent/tree/main/kitetorrent-session/api) record them. They have the names of parameters as well. A check compares them with every build, so that nothing changes by accident.

Three things are not part of it:

- What is marked `@ExperimentalKiteTorrentApi`. It may change or go in any version. The compiler warns you until you opt in.
- What is marked `@InternalKiteTorrentApi`. It is for the modules of KiteTorrent, and the compiler refuses it.
- Texts for people: `message()` of an alert, the message of an exception, and `toString()`.

## What a version may change

| Version | May break your code | May add something |
|---|---|---|
| `0.x.Y`, a patch | no | yes |
| `0.X.0`, a minor version before 1.0 | yes, and the changelog says so under *Breaking* | yes |
| `X.0.0`, from 1.0 on | yes, and the changelog says so under *Breaking* | yes |
| Any other from 1.0 on | no | yes |

*Break* means that code which compiled does not compile any more, or that a compiled program stops working.

Some additions can still reach you:

- `TorrentAddSpec`, `TorrentRuntimeOptions` and `ResumeSnapshot` get new parameters with defaults in minor versions. Name the arguments when you make one, and compile again when you update.
- Alerts, `TorrentEvent`, `Area`, `FailureKind` and the other enums get new members in minor versions. Have an `else` in a `when` over them.
- A setting that had no effect may get one. The changelog says so.

## Before something goes

Something that goes is marked `@Deprecated` first, with what to use instead, and stays that way for at least one minor version. In that time it works as before. If that is not possible, because it is unsafe for example, the changelog says why.

`consumer/` in the repository uses the API like an app does. What is deprecated keeps a use there until it goes, so that a test shows that it still works.

## Who decides, and how long a version is looked after

The maintainer approves each change of the recorded API. Such a change is in the diff of the commit.

There is no fixed schedule for releases. Fixes go into the newest version only.

## Saved data

Resume data and the state of the DHT that an earlier version saved are either read, or refused as a whole. If they are refused, the files are checked again, or the DHT is joined anew. Nothing on disk is lost by that.
