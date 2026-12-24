// Collects the tests of a Kotlin/JS test module and runs them. Node and the browser share it.

/** A test that runs longer than this fails, as it does under Mocha. Long work holds the event loop. */
export const TEST_LIMIT_MS = 2000;

const root = { name: "", children: [], skipped: false };
let current = root;

function suite(name, body, skipped) {
  const node = { name, children: [], skipped: skipped || current.skipped };
  current.children.push(node);
  const parent = current;
  current = node;
  try {
    body();
  } finally {
    current = parent;
  }
}

globalThis.describe = (name, body) => suite(name, body, false);
globalThis.xdescribe = (name, body) => suite(name, body, true);
globalThis.it = (name, body) => current.children.push({ name, body, skipped: current.skipped });
globalThis.xit = (name, body) => current.children.push({ name, body, skipped: true });

/** Import the test module at [url], run it, and return the counts. [log] gets one line per failure. */
export async function runTests(url, log) {
  await import(url);
  const counts = { passed: 0, failed: 0, ignored: 0 };

  async function runOne(test) {
    const started = performance.now();
    let timer;
    const limit = new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(`still running after ${TEST_LIMIT_MS} ms`)), TEST_LIMIT_MS);
    });
    try {
      // An asynchronous test, such as one that uses runTest, returns a promise.
      await Promise.race([test.body(), limit]);
    } finally {
      clearTimeout(timer);
    }
    // A synchronous test cannot be interrupted, so it is measured afterwards.
    const elapsed = performance.now() - started;
    if (elapsed > TEST_LIMIT_MS) throw new Error(`took ${Math.round(elapsed)} ms, the limit is ${TEST_LIMIT_MS} ms`);
  }

  async function run(node, path) {
    for (const child of node.children) {
      const name = path ? `${path}.${child.name}` : child.name;
      if (child.children) {
        await run(child, name);
      } else if (child.skipped) {
        counts.ignored++;
      } else {
        try {
          await runOne(child);
          counts.passed++;
        } catch (error) {
          counts.failed++;
          log(`Failed ${name}: ${error?.stack ?? error}`);
        }
      }
    }
  }

  await run(root, "");
  log(`${counts.passed} passed, ${counts.failed} failed, ${counts.ignored} ignored`);
  return counts;
}
