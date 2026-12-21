import { runContextTests } from './context.test.mjs';
import { runWebToolsTests } from './web_tools.test.mjs';

const contextPassed = await runContextTests();
const webToolsPassed = await runWebToolsTests();

for (const name of [...contextPassed, ...webToolsPassed]) {
  console.log(`PASS ${name}`);
}

const total = contextPassed.length + webToolsPassed.length;
console.log(
  `\nALL PASSED: ${contextPassed.length} context + ${webToolsPassed.length} web_tools = ${total} domain06 test groups.`
);
