// Runs a Kotlin/JS test module in Node: node runner.mjs <module.mjs>
import { createRequire } from "node:module";
import { pathToFileURL } from "node:url";
import { runTests } from "./harness.mjs";

// kotlinx-io loads Node modules with eval('require'). The toolchain links ES modules, which have no require.
globalThis.require = createRequire(import.meta.url);

const counts = await runTests(pathToFileURL(process.argv[2]).href, console.log);
process.exitCode = counts.failed > 0 || counts.passed === 0 ? 1 : 0;
