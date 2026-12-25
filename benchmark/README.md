# Benchmarks

Three modules, none of which is published:

- `benchmark-core`: the harness and the benchmarks of the core. It depends on nothing else, so the same code runs on the JVM, in Node, on Android and on an Apple simulator.
- `benchmark-jvm`: adds the disk, the transports, whole downloads, and a torrent under load.
- `benchmark-js`: runs `benchmark-core` in Node.

## Run them

A table for some of them, as a first look:

```bash
KITE_FILTER=picker KITE_MS=200 ./kotlin run -m benchmark-jvm
```

A report as JSON, with the environment it ran in and the size of the artifacts:

```bash
python3 .github/scripts/benchmark.py run --target jvm --target node --sizes --out new.json
```

Each target runs three times, in a process of its own (`--rounds`). What the runtime makes of the code differs from one process to the next, and one process alone looks more certain than it is.

The benchmarks of the core on an Android device that `adb` sees, or on an emulator that the script starts:

```bash
python3 .github/scripts/benchmark.py run --target android --emulator 37.2 --out android.json
```

And on a Mac, as an optimized program in the newest iPhone simulator:

```bash
python3 .github/scripts/benchmark.py run --target ios --out ios.json
```

An emulator and a simulator are no phones. Their numbers show what a change does, and not how fast a phone is. Neither can count what is allocated.

The workflow *Benchmarks* makes three reports on machines of GitHub: `linux`, `android` and `ios`. Start it in the *Actions* tab. The files are the artifacts of the run.

## Read them

Each result has the median time of one operation, the quartiles around it, the 99th percentile, the maximum, and the bytes that one operation allocates. Whole downloads and transports are per MiB. A comparison ignores up to 32 bytes more or less, which is noise of the measurement, so the smallest operations can grow by that without a report.

`session/lock-wait` is how long a question to a torrent has to wait while it downloads from 20 peers. It shows how long the lock of the torrent is held.

`memory/session` is what a torrent with 100,000 pieces keeps on the heap. It is in the column for allocation, and has no time.

## Compare them

```bash
python3 .github/scripts/benchmark.py compare benchmark/baselines/2026-12-25-linux.json new.json
```

It fails when something got worse than its budget allows, and when something that was measured before is missing. Use `--partial` for a report that was made with `--filter` or without some target. The budgets are at the top of the script:

- Allocation: 10% more. This is compared between any two machines, because it hardly depends on them. Results of many threads vary, so they get 50%.
- Time: 35% more, and the quartiles of the two reports do not overlap in any round. This is only compared when both ran in the same environment.
- The 99th percentile of `session/lock-wait`: twice as much, and no round of the one report is like any round of the other. The maximum is not compared, because a single pause of the garbage collector decides it.
- Size of an artifact: 5% more.

`benchmark.py self-test` makes results worse on purpose and checks that this is noticed.

## When

Not for every commit, because shared machines are too noisy for that. Run them before and after a change that is about speed, and before a release. Compare a release with the newest file of the same kind in `baselines/`, and add the new one, so that the files show the trend. The workflow is good enough for that. The machines of GitHub are shared and not always of the same kind: allocations and sizes are compared in any case, and times only when the processor is the same. For a small change in time, run both reports on one machine that does nothing else.

## What the baselines show

`2026-12-24-linux.json` is from before the work on speed, from another machine and from a tree with changes that were not committed. The three files of 2026-12-25 are from the workflow, for commit 5881f70. Compared with the first file, some things allocate more, and these are the reasons:

- `disk/*`: the first file only counted the thread that asks, and the disk works in others. Nothing is known about a real difference.
- `picker/refill/sequential` and `picker/leave` (c769e71): the picker keeps its pieces in order, so that no request goes through all of them. That is why `rarest` and `reverse` allocate less, up to 16,000 times with a million pieces.
- `torrent/parse` (dc39f63): a torrent that contradicts itself is refused.
- `resume/*` and `session/save-resume` (bccf593): resume data has the size and time of each file, to see which one has changed.
- The artifacts have more in them.
